import { it } from './fixtures/coordinator.fixture';
import { serveRetryOrigins } from './fixtures/worker-provisioning.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('keeps the first assignment wait and worker bars on the session axis when filtering', async ({coordinator: c, actorCalled, page}) => {
  await serveRetryOrigins(page);
  await page.route('**/api/v1/sessions/sess-origin', route => {
    const session = { sessionId: 'sess-origin', startedAt: 100000, finishedAt: 184898, status: 'PASSED',
      projectName: 'Timing fixture', modules: ['core', 'runtime'], serialDurationMs: 108000 };
    const partitions = [
      { workerId: 'one', moduleName: 'core', startedAt: 143972, finishedAt: 165332 },
      { workerId: 'two', moduleName: 'runtime', startedAt: 150000, finishedAt: 183759 },
    ].map(p => ({ ...p, partitionId: p.moduleName, state: 'COMPLETED', attempt: 1, workUnits: [] }));
    return route.fulfill({ json: { session, firstSubmittedAt: 103076, partitions, tests: [] } });
  });
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin),
    open(c.url, 'session/sess-origin/waterfall'));
  const metrics = page.locator('.session-timing strong');
  await it.expect(metrics).toHaveText(['84.9s', '40.9s', '39.8s']);
  const wait = page.getByRole('img', {name: 'Time to first assignment · 40.9s', exact: true});
  await it.expect(wait).toBeVisible();
  const bars = page.locator('.waterfall-bar');
  const start = await bars.nth(1).locator('rect').first().getAttribute('x');
  await page.locator('.module-choices').getByRole('button', {name: 'runtime', exact: true}).click();
  await it.expect(bars).toHaveCount(1);
  await it.expect(bars.locator('rect').first()).toHaveAttribute('x', start!);
  await it.expect(metrics).toHaveText(['84.9s', '40.9s', '39.8s']);
  await it.expect(wait).toBeVisible();
});
