import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link } from './ui/account';
import { screenTitle, feedback } from './questions/screen';

it('first setup survives restart and remembered sessions require explicit resume', async ({ coordinator: c, actorCalled, request, page }) => {
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin));
  await c.restart();
  it.expect((await request.post(c.url+'/api/setup/admin',{data:c.admin})).status()).toBe(409);
  await actor.attemptsTo(signIn(c.url,c.admin),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
  const old=(await page.context().cookies()).find(x=>x.name==='CTD_SESSION')!;
  const account=()=>page.request.get(c.url+'/api/account');
  const identity = await (await account()).json();
  const run = await page.request.post(c.url+'/api/v1/sessions',{headers:{'X-CSRF-Token':identity.csrfToken,'X-CTD-Protocol':'1'},data:{projectName:'Idle checks'}});
  const runPath = '/api/v1/sessions/' + (await run.json()).sessionId;
  it.expect((await page.request.post(c.url+'/api/session/activity',{headers:{'X-CSRF-Token':identity.csrfToken}})).status()).toBeLessThan(300);
  await page.evaluate(async path => {
    const response = await fetch(path+'/events');
    const reader = response.body!.getReader();
    await reader.read();
    (window as any).streamFinished = (async () => {
      while (!(await reader.read()).done) { /* Drain queued replay frames. */ }
      return true;
    })();
  }, runPath);
  await c.advance(1_799_000);
  it.expect((await page.request.get(c.url+runPath)).status()).toBe(200);
  it.expect((await account()).status()).toBe(200);
  await c.advance(1000);
  it.expect(await page.evaluate(()=>(window as any).streamFinished)).toBe(true);
  it.expect((await account()).status()).toBe(401);
  await page.reload();
  await actor.attemptsTo(Wait.until(screenTitle(),equals('Your session is paused')));
  const otherTab = await page.context().newPage();
  const pausedTab = await page.context().newPage();
  try {
    await pausedTab.goto(c.url+'/ui/index.html#profile');
    const delayedResume = pausedTab.getByRole('button',{name:'Resume session'});
    await it.expect(delayedResume).toBeVisible();
    await otherTab.goto(c.url+'/ui/index.html#profile');
    const otherResume = otherTab.getByRole('button',{name:'Resume session'});
    await it.expect(otherResume).toBeVisible();
    let resumed = 0;
    page.context().on('request', req => {
      if (req.method() === 'POST' && new URL(req.url()).pathname === '/api/session/resume') resumed++;
    });
    await Promise.all([otherResume.click(), actor.attemptsTo(Click.on(button('Resume session')))]);
    await actor.attemptsTo(Wait.until(screenTitle(),equals('Profile')));
    await it.expect(otherTab.getByRole('heading',{name:'Profile', exact:true})).toBeVisible();
    it.expect(resumed).toBe(1);
    await c.advance(30 * 60_000);
    await delayedResume.click();
    await it.expect(pausedTab.getByRole('heading',{name:'Profile', exact:true})).toBeVisible();
    it.expect(resumed).toBe(2);
  } finally {
    await pausedTab.close();
    await otherTab.close();
  }
  await actor.attemptsTo(signOut(c.url));
  it.expect((await request.get(c.url+'/api/account',{headers:{Cookie:old.name+'='+old.value}})).status()).toBe(401);
});
it('remember cookie stops offering resume at its 30-day deadline',async ({coordinator:c,actorCalled,page})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
  await c.advance(30*24*3600*1000);
  it.expect((await (await page.request.get(c.url+'/api/session/resume')).json()).available).toBe(false);
  await page.reload();
  await actor.attemptsTo(Wait.until(screenTitle(),equals('Sign in to your dashboard')));
});
