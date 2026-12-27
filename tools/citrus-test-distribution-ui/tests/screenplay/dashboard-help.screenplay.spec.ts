import { Interaction } from '@serenity-js/core';
import { administrator } from './actors';
import { it } from './fixtures/coordinator.fixture';
import { open, setup, signIn } from './tasks/accounts';

it('Help opens the packaged manual beside the current dashboard page', async ({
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
  await it.expect(guide.getByRole('heading', { level: 1 })).toHaveText('Citrus Test Distribution');
  await it.expect(guide.locator('.ctd-guide-shot img').first()).toHaveJSProperty('complete', true);
  await it.expect(guide.locator('.ctd-guide-shot img').first()).not.toHaveJSProperty('naturalWidth', 0);
  await it.expect(guide.locator('#footer, #footer-sponsor')).toHaveCount(0);
  const logo = await guide.locator('#toctitle').evaluate(title => getComputedStyle(title,'::before').backgroundImage);
  it.expect(logo).toContain('/images/ctd/wordmark.png');
  const sections = guide.getByRole('navigation', { name: 'Manual sections' });
  const headings = await guide.locator('#content h2[id], #content h3[id], #content h4[id]').evaluateAll(nodes => nodes.map(node => '#' + node.id));
  const links = await sections.getByRole('link').evaluateAll(nodes => nodes.map(node => node.getAttribute('href')));
  it.expect(links).toEqual(headings);
  const pools = sections.getByRole('link', { name: 'Pool credentials', exact: true });
  await pools.click();
  await it.expect(guide).toHaveURL(/#ctd-guide-pool-credentials$/);
  await it.expect(pools).toHaveAttribute('aria-current', 'location');

  // Use the dashboard's real toggle to verify the already-open Help tab updates.
  await it.expect(guide.locator('html')).toHaveAttribute('data-theme', 'dark');
  await page.getByRole('button', { name: 'Toggle dark or light theme' }).click();
  await it.expect(guide.locator('html')).toHaveAttribute('data-theme', 'light');
  await guide.reload();
  await it.expect(guide.locator('html')).toHaveAttribute('data-theme', 'light');

  await guide.setViewportSize({ width: 390, height: 844 });
  const menu = guide.getByRole('button', { name: 'Manual sections' });
  await it.expect(menu).toHaveAttribute('aria-expanded', 'false');
  await menu.click();
  await sections.getByRole('link', { name: 'Build Sessions', exact: true }).click();
  await it.expect(guide).toHaveURL(/#build-sessions$/);
  await it.expect(menu).toHaveAttribute('aria-expanded', 'false');
  await it.expect(guide.locator('#build-sessions')).toBeInViewport();
  await it.expect(page).toHaveURL(/#providers$/);
});
