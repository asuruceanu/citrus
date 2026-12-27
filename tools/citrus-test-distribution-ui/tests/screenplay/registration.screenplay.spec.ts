import { Ensure, equals } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter } from '@serenity-js/web';
import { BrowseTheWebWithPlaywright } from '@serenity-js/playwright';
import { it } from './fixtures/coordinator.fixture';
import { administrator } from './actors';
import { setup, signIn, open, configureGitHub } from './tasks/accounts';
import { field,button,link } from './ui/account';
import { screenTitle,feedback } from './questions/screen';

it('an administrator can close and reopen direct Member sign-up',async ({coordinator:ctd,actorCalled,request,browser})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(ctd.url,ctd.admin),signIn(ctd.url,ctd.admin),
    open(ctd.url,'providers'),Wait.until(screenTitle(),equals('Authentication Providers')),Click.on(field('registration')));
  await it.expect.poll(async()=> (await (await request.get(ctd.url+'/api/auth/info')).json()).registration.enabled).toBe(false);
  const denied=await request.post(ctd.url+'/api/register',{data:ctd.member});
  it.expect(denied.status()).toBe(403);
  const context = await browser.newContext();
  try {
  const tab = await context.newPage();
  const guest = actorCalled('Visitor').whoCan(BrowseTheWebWithPlaywright.usingPage(tab));
  await guest.attemptsTo(open(ctd.url,'register'),Wait.until(screenTitle(),equals('Sign in to your dashboard')));
  await it.expect(tab.getByRole('link',{name:'Sign up'})).toHaveCount(0);
  await actor.attemptsTo(Click.on(field('registration')));
  await it.expect.poll(async()=> (await (await request.get(ctd.url+'/api/auth/info')).json()).registration.enabled).toBe(true);
  await guest.attemptsTo(open(ctd.url,'register'),Wait.until(screenTitle(),equals('Create your account')),
    Enter.theValue(ctd.member.email).into(field('email')),Enter.theValue(Masked.valueOf(ctd.member.password)).into(field('password')),
    Enter.theValue('weak').into(field('password')),Enter.theValue('weak').into(field('confirmPassword')),Click.on(button('Create account')),
    Ensure.that(feedback(),equals('Use at least 15 characters for your password.')),
    Enter.theValue(Masked.valueOf(ctd.member.password)).into(field('password')),Enter.theValue('different').into(field('confirmPassword')),Click.on(button('Create account')),
    Ensure.that(feedback(),equals('Passwords do not match')),
    Enter.theValue(Masked.valueOf(ctd.member.password)).into(field('confirmPassword')),Click.on(button('Create account')),
    Wait.until(screenTitle(),equals('Account created')));
  await tab.getByRole('link',{name:/Continue to sign in/}).click();
  await guest.attemptsTo(open(ctd.url,'register'),Wait.until(screenTitle(),equals('Create your account')));
  await tab.reload();
  await it.expect(tab.locator('dd code:visible')).toHaveCount(0);
  } finally { await context.close(); }
});

it.describe('closed registration before first startup', () => {
  it.use({ registrationClosedAtStartup: true });
  it('the welcome page creates the first admin while public registration stays closed', async ({coordinator: c, actorCalled, request}) => {
    const info = () => request.get(c.url + '/api/auth/info').then(response => response.json());
    it.expect((await info()).registration.enabled).toBe(false);
    await actorCalled(administrator).attemptsTo(setup(c.url, c.admin));
    it.expect((await request.post(c.url + '/api/register', {data: c.member})).status()).toBe(403);
    it.expect((await info()).registration.enabled).toBe(false);
  });
});

it('GitHub registration opens the shared dashboard without a remembered session', async ({coordinator:c,actorCalled,browser}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url));
  const context = await browser.newContext();
  try {
    const tab = await context.newPage();
    const guest = actorCalled('GitHub registrant').whoCan(BrowseTheWebWithPlaywright.usingPage(tab));
    await guest.attemptsTo(open(c.url,'register'),Wait.until(screenTitle(),equals('Create your account')),Click.on(link('Continue with GitHub')),
      open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
    await c.advance(1_800_000);
    await tab.reload();
    await guest.attemptsTo(Wait.until(screenTitle(),equals('Sign in to your dashboard')));
  } finally {await context.close();}
});
