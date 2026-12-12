import { installTestProvisioner } from './worker-provisioning.fixture';
import { it as base } from '@serenity-js/playwright-test';
import { spawn, type ChildProcessWithoutNullStreams } from 'node:child_process';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { createInterface } from 'node:readline';
import { once } from 'node:events';
import { randomBytes, randomUUID } from 'node:crypto';
import { controlledGitHub } from './github.fixture';

type Coordinator = {url:string, admin:{email:string,password:string}, member:{email:string,password:string},
  github:Awaited<ReturnType<typeof controlledGitHub>>, advance:(ms:number)=>Promise<void>,restart:()=>Promise<void>};

export const it = base.extend<{coordinator:Coordinator,registrationClosedAtStartup:boolean, workerProvisioning:boolean}>({
  registrationClosedAtStartup: [false, {option:true}],
  workerProvisioning: [false, {option:true}],
  coordinator: async ({registrationClosedAtStartup,workerProvisioning},use,info) => {
    const directory = await mkdtemp(path.join(tmpdir(),'ctd-browser-'));
    if (workerProvisioning) await installTestProvisioner(directory);
    const target = path.resolve('../citrus-test-distribution-coordinator/target');
    const github = await controlledGitHub();
    const key='base64:'+randomBytes(32).toString('base64');
    let now = Date.now();
    let child:ChildProcessWithoutNullStreams;
    let stopping = false;
    let processFailure: Error | undefined;
    let clockQueue = Promise.resolve();
    const diagnostics:string[]=[];
    const pending=new Map<string,{ok:(s:string)=>void,fail:(e:Error)=>void}>();
    function wait(prefix:string) {
      return new Promise<string>((resolve,reject)=>{
        const timer=setTimeout(()=>{pending.delete(prefix);reject(new Error('Coordinator timed out waiting for '+prefix));},20000);
        pending.set(prefix,{ok:s=>{clearTimeout(timer);resolve(s);},fail:e=>{clearTimeout(timer);reject(e);}});
      });
    }
    async function start(first = false) {
      stopping = false;
      child=spawn('java',['-cp',directory+path.delimiter+target+'/test-classes'+path.delimiter+target+'/lib/*',
        'org.citrusframework.distribution.coordinator.BrowserTestLauncher',directory,String(now),github.url,String(first && registrationClosedAtStartup)],
        {env:{...process.env,CITRUS_DIST_ENCRYPTION_KEY:key}});
      const ready=wait('READY');
      for (const stream of [child.stdout, child.stderr]) createInterface({input:stream}).on('line',line=>{
        const prefix=line.split(' ',1)[0];
        if (pending.has(prefix)) {pending.get(prefix)!.ok(line.slice(prefix.length+1));pending.delete(prefix);}
        // Preserve actionable Java locations without HTTP bodies, headers, cookies or credential values.
        const stack=line.match(/^\s*at (org\.citrusframework\.[\w.$]+\([\w.]+:\d+\))/);
        if(stack && diagnostics.length<200) diagnostics.push(stack[1]);
      });
      const reportFailure = (error: Error) => {
        if (!stopping) processFailure = error;
        for (const waiter of pending.values()) waiter.fail(error);
        pending.clear();
      };
      child.once('error', reportFailure);
      child.stdin.on('error', reportFailure);
      child.once('exit',code=>reportFailure(new Error('Coordinator exited '+code)));
      const url = await ready;
      const health = await fetch(url+'/health',{signal:AbortSignal.timeout(5000)});
      if (!health.ok) throw new Error('Coordinator health check returned '+health.status);
      return url;
    }
    async function stop() {
      if (!child || child.exitCode!==null || child.signalCode!==null) return;
      stopping = true;
      const exited=once(child,'exit');
      const kill=setTimeout(()=>child.kill('SIGKILL'),10000);
      child.stdin.end('stop\n');
      try {await exited;} finally {clearTimeout(kill);}
    }
    const fixture:Coordinator={url:'',admin:{email:'admin@example.org',password:'Ct9!' + randomUUID()},member:{email:'member@example.org',password:'Ct9!' + randomUUID()},github,
      advance(ms) {
        clockQueue = clockQueue.then(async () => {
          if (processFailure) throw processFailure;
          if (!Number.isSafeInteger(ms) || ms < 0) throw new Error('Invalid time advance');
          const ack=wait('ACK');
          child.stdin.write('advance '+ms+'\n');
          const time = Number(await ack);
          if (time !== now + ms) throw new Error('Unexpected coordinator time acknowledgement');
          now = time;
        });
        return clockQueue;
      },
      async restart(){await stop();fixture.url=await start();}};
    try {
      fixture.url=await start(true);await use(fixture);
    } finally {
      try { await stop(); }
      finally {
        try { await github.close(); }
        finally { await rm(directory,{recursive:true,force:true}); }
      }
      if(processFailure || info.status!==info.expectedStatus) {
        const log = info.outputPath('coordinator.log');
        await writeFile(log, diagnostics.join('\n'));
        await info.attach('coordinator.log', {path: log, contentType:'text/plain'});
      }
      if (processFailure) throw processFailure;
    }
  },
});
