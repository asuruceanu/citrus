import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link } from './ui/account';
import { screenTitle, feedback } from './questions/screen';

it('private profiles import once and preserve CTD edits after a GitHub rename',async ({coordinator:c,actorCalled,page})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url),signOut(c.url),
    Click.on(link('Continue with GitHub')),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
  it.expect((await (await page.request.get(c.url+'/api/account')).json()).firstName).toBe('GitHub');
  await actor.attemptsTo(Enter.theValue('Edited').into(field('firstName')),Click.on(button('Save changes')),
    Wait.until(feedback(),equals('Profile saved')),signOut(c.url));
  c.github.identity.name='Renamed External';
  await actor.attemptsTo(Click.on(link('Continue with GitHub')),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')),
    open(c.url,'change-password'),Wait.until(screenTitle(),equals('Access denied')));
  it.expect((await (await page.request.get(c.url+'/api/account')).json()).firstName).toBe('Edited');
});

it('private primary email, local identity and organizations are checked on callback', async ({coordinator:c,actorCalled,page,browser}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url));
  const adminHeaders = {'X-CSRF-Token':(await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const provider = c.url + '/api/admin/authentication-providers/github';
  const guest = await browser.newContext();
  try {
    const tab = await guest.newPage();
    async function attempt() {
      await tab.goto(c.url+'/oauth2/authorization/github');
      return (await tab.request.get(c.url+'/api/account')).status();
    }
    c.github.identity.verified = false;
    it.expect(await attempt()).toBe(401);
    c.github.identity.verified = true;
    c.github.identity.email = c.admin.email;
    it.expect(await attempt()).toBe(401);
    c.github.identity.email = 'private@example.org';
    it.expect((await page.request.patch(provider,{headers:adminHeaders,data:{allowedOrganizations:['required']}})).status()).toBe(200);
    it.expect(await attempt()).toBe(401);
    c.github.identity.org = 'required';
    it.expect((await page.request.put(c.url+'/api/admin/registration',{headers:adminHeaders,data:{enabled:false}})).status()).toBe(200);
    it.expect(await attempt()).toBe(200);
    it.expect((await tab.request.get(provider)).status()).toBe(403);
  } finally { await guest.close(); }
});

it('disabling GitHub cancels pending attempts across re-enable and preserves signed-in sessions and settings', async ({coordinator:c,actorCalled,page,browser}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url));
  const provider = '/api/admin/authentication-providers/github';
  const headers = {'X-CSRF-Token':(await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const signed = await browser.newContext(), pending = await browser.newContext();
  try {
    const tab = await signed.newPage();
    await tab.goto(c.url+'/oauth2/authorization/github');
    const info = () => tab.request.get(c.url+'/api/account');
    it.expect((await info()).status()).toBe(200);
    const start = await pending.request.get(c.url+'/oauth2/authorization/github',{maxRedirects:0});
    const authorize = await pending.request.get(start.headers().location,{maxRedirects:0});
    const callback = authorize.headers().location;
    for (const enabled of [false,true]) {
      it.expect((await page.request.patch(c.url+provider,{headers,data:{enabled}})).status()).toBe(200);
      it.expect((await info()).status()).toBe(200);
      if (!enabled) {
        const unavailable = await pending.request.get(c.url+'/oauth2/authorization/github',{maxRedirects:0});
        it.expect(unavailable.headers().location).toContain('error=github');
      }
    }
    const denied = await pending.request.get(callback,{maxRedirects:0});
    it.expect(denied.headers().location).toContain('error=github');
    it.expect((await pending.request.get(c.url+'/api/account')).status()).toBe(401);
    await c.restart();
    const fresh = await pending.newPage();
    await fresh.goto(c.url+'/oauth2/authorization/github');
    it.expect((await pending.request.get(c.url+'/api/account')).status()).toBe(200);
  } finally { await signed.close(); await pending.close(); }
});

it('registration and two GitHub attempts in separate tabs keep their chosen remember setting', async ({coordinator:c,actorCalled,browser}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url));
  const guest = await browser.newContext();
  try {
    const registration = await guest.newPage();
    await registration.goto(c.url+'/ui/index.html#register');
    const link = registration.getByRole('link',{name:'Continue with GitHub'});
    await it.expect(link).toHaveAttribute('href',/rememberMe=false$/);
    // Hold the first callback while another tab starts a remembered attempt.
    const start = await guest.request.get(c.url+await link.getAttribute('href'),{maxRedirects:0});
    const callback = (await guest.request.get(start.headers().location,{maxRedirects:0})).headers().location;
    const login = await guest.newPage();
    await login.goto(c.url+'/ui/index.html#login');
    await login.getByRole('link',{name:'Continue with GitHub'}).click();
    await it.expect.poll(async()=> (await login.request.get(c.url+'/api/account')).status()).toBe(200);
    await c.advance(1_800_000);
    it.expect((await (await guest.request.get(c.url+'/api/session/resume')).json()).available).toBe(true);
    // An expired OAuth attempt fails. Start fresh independent choices and deliver them in reverse order.
    it.expect((await guest.request.get(callback,{maxRedirects:0})).headers().location).toContain('error=github');
    const begin = async (remember:boolean) => {
      const r = await guest.request.get(c.url+'/oauth2/authorization/github?rememberMe='+remember,{maxRedirects:0});
      return (await guest.request.get(r.headers().location,{maxRedirects:0})).headers().location;
    };
    const off = await begin(false), on = await begin(true);
    await guest.request.get(on);
    await guest.request.get(off);
    it.expect((await guest.request.get(c.url+'/api/account')).status()).toBe(200);
    await c.advance(1_800_000);
    it.expect((await (await guest.request.get(c.url+'/api/session/resume')).json()).available).toBe(false);
  } finally { await guest.close(); }
});
