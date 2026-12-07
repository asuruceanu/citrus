import { Click, Enter } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator } from './actors';
import { setup, signIn, open } from './tasks/accounts';
import { button, field } from './ui/account';

it('setup identifies all incomplete fields and returns focus to the first one', async ({
  coordinator,
  actorCalled,
  page,
}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(open(coordinator.url), Click.on(button('Create administrator')));
  await it.expect(page.locator('[name=email]')).toBeFocused();
  await it.expect(page.locator('input[aria-invalid=true]')).toHaveCount(3);
  await actor.attemptsTo(Enter.theValue('admin@example.org').into(field('email')));
  await it.expect(page.locator('[name=email]')).not.toHaveAttribute('aria-invalid', 'true');
  await it
    .expect(page.locator('[name=confirmPassword]'))
    .toHaveAccessibleDescription(/Confirm your new password/);
  it.expect(await (await page.request.get(coordinator.url + '/api/setup/status')).json()).toBe(false);
});

it('pool settings and key generation show inline errors and accept corrected inputs', async ({
  coordinator: c,
  actorCalled,
  page,
}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(
    setup(c.url, c.admin),
    signIn(c.url, c.admin),
    open(c.url, 'pools'),
  );
  await page.getByRole('button',{name:'Create Pool',exact:true}).click();
  await page.getByText('Scheduling options',{exact:true}).click();
  await actor.attemptsTo(
    Enter.theValue('   ').into(field('displayName')),
    Enter.theValue('101').into(field('splitAheadWorkers')),
  );
  const editor = page.locator('#pool-editor');
  await editor.getByRole('button', { name: 'Create pool', exact: true }).click();
  await it.expect(editor.locator('[name=displayName]')).toBeFocused();
  await it.expect(editor.locator('[name=splitAheadWorkers]')).toHaveAccessibleDescription(/whole number/);
  await actor.attemptsTo(
    Enter.theValue('Validation pool').into(field('displayName')),
    Enter.theValue('2').into(field('splitAheadWorkers')),
  );
  await editor.getByRole('button', { name: 'Create pool', exact: true }).click();
  await page.getByRole('row').filter({hasText:'Validation pool'}).getByRole('button',{name:'Manage'}).click();
  await actor.attemptsTo(
    Enter.theValue('x'.repeat(513)).into(field('description')),
    Click.on(button('Generate key')),
  );
  await it.expect(page.locator('[name=description]')).toHaveAccessibleDescription(/512/);
  await actor.attemptsTo(
    Enter.theValue('Worker').into(field('description')),
    Click.on(button('Generate key')),
  );
  await it.expect(page.getByText('Registration key generated', { exact: true })).toBeVisible();
});
