import { createServer } from 'node:http';
import { once } from 'node:events';
import { randomUUID } from 'node:crypto';

export async function controlledGitHub() {
  const identity = {id:123, login:'octo', name:'GitHub Member', email:'octo@example.org', verified:true, org:'team', deny:false};
  const codes = new Set<string>();
  const tokens = new Set<string>();
  const server = createServer(async (req,res) => {
    const url = new URL(req.url!, 'http://localhost');
    if (url.pathname === '/login/oauth/authorize') {
      const callback = new URL(url.searchParams.get('redirect_uri')!);
      callback.searchParams.set('state',url.searchParams.get('state')!);
      if (identity.deny) callback.searchParams.set('error','access_denied');
      else { const code=randomUUID(); codes.add(code); callback.searchParams.set('code',code); }
      res.writeHead(302,{Location:callback.href}); res.end(); return;
    }
    res.setHeader('Content-Type','application/json');
    if (url.pathname === '/login/oauth/access_token') {
      let form=''; for await (const chunk of req) form+=chunk;
      if (!codes.delete(new URLSearchParams(form).get('code') || '')) {res.statusCode=400; res.end('{}');return;}
      const token=randomUUID();tokens.add(token);res.end(JSON.stringify({access_token:token,token_type:'bearer'}));return;
    }
    if (!tokens.has((req.headers.authorization || '').replace(/^Bearer /,''))) {res.statusCode=401;res.end('{}');return;}
    const responses:Record<string,unknown>={'/user':{id:identity.id,login:identity.login,name:identity.name,email:null},
      '/user/emails':[{email:identity.email,primary:true,verified:identity.verified},{email:"secondary@example.org",primary:false,verified:true}],'/user/orgs':[{login:identity.org}]};
    if (['/user/emails','/user/orgs'].includes(url.pathname) && !url.searchParams.has('page')) {
      res.setHeader('Link', '<'+url.pathname+'?per_page=100&page=2>; rel="next"');
      res.end('[]');
      return;
    }
    res.end(JSON.stringify(responses[url.pathname] ?? {}));
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  const address=server.address() as {port:number};
  return {identity,url:'http://127.0.0.1:'+address.port,close:()=>new Promise<void>(resolve=>server.close(()=>resolve()))};
}
