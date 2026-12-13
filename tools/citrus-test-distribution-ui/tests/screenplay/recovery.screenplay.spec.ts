import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link } from './ui/account';
import { screenTitle, feedback } from './questions/screen';

it('closed registration still offers public password recovery',async ({coordinator:c,actorCalled})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'providers'),
    Wait.until(screenTitle(),equals('Authentication Providers')),Click.on(field('registration')),
    signOut(c.url),Click.on(link('Forgot password?')),Wait.until(screenTitle(),equals('Forgot password?')),
    Click.on(link('Return to login')),Wait.until(screenTitle(),equals('Sign in to your dashboard')));
});
it('cancelled GitHub sign-in returns to Login and permits a fresh attempt',async ({coordinator:c,actorCalled,page})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url),signOut(c.url));
  c.github.identity.deny=true;
  await actor.attemptsTo(Click.on(link('Continue with GitHub')),Wait.until(feedback(),equals('GitHub sign-in wasn’t completed')));
  it.expect((await page.request.get(c.url+'/api/account')).status()).toBe(401);
  c.github.identity.deny=false;
  await actor.attemptsTo(Click.on(link('Continue with GitHub')),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
});
