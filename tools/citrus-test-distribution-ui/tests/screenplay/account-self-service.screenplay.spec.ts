import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link } from './ui/account';
import { screenTitle, feedback } from './questions/screen';

it('a local Member can save a profile and replace their password',async ({coordinator:c,actorCalled,request,page})=>{
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin));
  it.expect((await request.post(c.url+'/api/register',{data:c.member})).status()).toBe(200);
  const actor=actorCalled(member);
  await actor.attemptsTo(signIn(c.url,c.member),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')),
    Enter.theValue('Carla').into(field('firstName')),Click.on(button('Save changes')),Wait.until(feedback(),equals('Profile saved')));
  await it.expect(page.locator('.account-menu strong')).toHaveText('Carla');
  await page.reload();
  await it.expect(page.locator('[name=firstName]')).toHaveValue('Carla');
  const changed={...c.member,password:c.member.password+'-new'};
  await actor.attemptsTo(open(c.url,'change-password'),Wait.until(screenTitle(),equals('Change password')),
    Enter.theValue(Masked.valueOf(c.member.password)).into(field('currentPassword')),
    Enter.theValue(Masked.valueOf(changed.password)).into(field('newPassword')),
    Enter.theValue(Masked.valueOf(changed.password)).into(field('confirmPassword')),Click.on(button('Change password')),
    Wait.until(feedback(),equals('Password changed')));
  it.expect((await request.post(c.url+'/api/authenticate',{form:{username:c.member.email,password:c.member.password}})).status()).toBe(401);
  await actor.attemptsTo(signOut(c.url),signIn(c.url,changed),open(c.url,'profile'),Wait.until(screenTitle(),equals('Profile')));
});
