import { Click } from '@serenity-js/web';
import { administrator } from './actors';
import { it } from './fixtures/coordinator.fixture';
import { open, setup, signIn } from './tasks/accounts';
import { link } from './ui/account';

it('Help opens the packaged guide beside the current dashboard page', async ({
  coordinator, actorCalled, page,
}) => {
  const actor = actorCalled(administrator);
  await page.setViewportSize({ width: 1280, height: 850 });
  await actor.attemptsTo(setup(coordinator.url, coordinator.admin), signIn(coordinator.url, coordinator.admin),
    open(coordinator.url, 'providers'));
  const popup = page.waitForEvent('popup');
  await actor.attemptsTo(Click.on(link('Help')));
  const guide = await popup;
  await it.expect(guide.getByRole('heading', { level: 1 })).toHaveText('Citrus Test Distribution dashboard guide');
  await it.expect(guide.locator('.ctd-guide-shot img').first()).toHaveJSProperty('complete', true);
  await it.expect(guide.locator('.ctd-guide-shot img').first()).not.toHaveJSProperty('naturalWidth', 0);
  await it.expect(page).toHaveURL(/#providers$/);
});
