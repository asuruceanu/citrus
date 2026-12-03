import { Interaction } from '@serenity-js/core';
import { administrator } from './actors';
import { it } from './fixtures/coordinator.fixture';
import { open, setup, signIn } from './tasks/accounts';

it('Help opens the packaged guide beside the current dashboard page', async ({
  coordinator, actorCalled, page,
}) => {
  const actor = actorCalled(administrator);
  await page.setViewportSize({ width: 1280, height: 850 });
  await actor.attemptsTo(setup(coordinator.url, coordinator.admin), signIn(coordinator.url, coordinator.admin),
    open(coordinator.url, 'providers'));
  const popup = page.waitForEvent('popup');
  await it.expect(page.getByRole('heading', { name: 'Authentication Providers', exact: true })).toBeVisible();
  await actor.attemptsTo(Interaction.where('#actor opens dashboard Help', () =>
    page.getByRole('link', { name: 'Help (opens in a new tab)' }).click()));
  const guide = await popup;
  await it.expect(guide.getByRole('heading', { level: 1 })).toHaveText('Citrus Test Distribution dashboard guide');
  await it.expect(guide.locator('.ctd-guide-shot img').first()).toHaveJSProperty('complete', true);
  await it.expect(guide.locator('.ctd-guide-shot img').first()).not.toHaveJSProperty('naturalWidth', 0);
  await it.expect(guide.locator('#footer, #footer-sponsor')).toHaveCount(0);
  const logo = await guide.locator('#toctitle').evaluate(title => getComputedStyle(title,'::before').backgroundImage);
  it.expect(logo).toContain('/images/ctd/wordmark.png');
  await it.expect(page).toHaveURL(/#providers$/);
});
