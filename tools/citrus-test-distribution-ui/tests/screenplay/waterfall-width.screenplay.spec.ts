import { it } from './fixtures/coordinator.fixture';
import { serveRetryOrigins } from './fixtures/worker-provisioning.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('aligns the waterfall with both content gutters across viewport widths', async ({coordinator: c, actorCalled, page}) => {
  await serveRetryOrigins(page);
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin),
    open(c.url, 'session/sess-origin/waterfall'));
  const card = page.locator('.card').filter({ has: page.locator('#waterfall-heading') });
  for (const width of [2048, 1280, 390]) {
    await page.setViewportSize({ width, height: 900 });
    await it.expect(card).toBeVisible();
    const gutters = await card.evaluate(el => {
      const main = el.closest('main')!;
      const rect = el.getBoundingClientRect();
      return {
        left: Math.round(rect.left - main.getBoundingClientRect().left),
        right: Math.round(document.documentElement.clientWidth - rect.right),
        padding: parseInt(getComputedStyle(main).paddingInlineEnd, 10),
      };
    });
    it.expect(gutters.left).toBe(gutters.padding);
    it.expect(gutters.right).toBe(gutters.padding);
  }
});
