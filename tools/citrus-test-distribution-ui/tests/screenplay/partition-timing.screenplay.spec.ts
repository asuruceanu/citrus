import { it } from './fixtures/coordinator.fixture';
import { serveRetryOrigins } from './fixtures/worker-provisioning.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('opens timing for the selected attempt and preserves historical measurements', async ({coordinator, actorCalled, page}) => {
  await serveRetryOrigins(page);
  await page.route('**/api/v1/sessions/sess-origin', async route => {
    const session = {sessionId: 'sess-origin', status: 'PASSED', startedAt: 1000, finishedAt: 5000};
    const partition = {partitionId: 'retried', moduleName: 'tests', workerId: 'worker', workUnits: []};
    const partitions = [
      {...partition, attempt: 0, state: 'LOST', startedAt: 1100, finishedAt: 2100, workerOrigin: 'local'},
      {...partition, attempt: 1, state: 'COMPLETED', startedAt: 2200, finishedAt: 4200, workerOrigin: 'local',
        timing: {downloadMs: 0, downloads: 0, cacheHits: 12, downloadBytes: 0, preparationMs: 100,
          executorStartupMs: 0, reusedJvm: true, junitStartupMs: 140, executionMs: 1100,
          testSumMs: 1300, reportingMs: 40, overlapMs: 0}},
      {...partition, partitionId: 'managed', attempt: 1, state: 'COMPLETED', startedAt: 1500, finishedAt: 4500,
        workerOrigin: 'github-actions', timing: {downloadMs: 900, downloads: 2, cacheHits: 3, downloadBytes: 2048,
          preparationMs: 60, executorStartupMs: 111, reusedJvm: false, junitStartupMs: 140, executionMs: 950,
          testSumMs: 1200, reportingMs: 40, overlapMs: 0}},
    ];
    await route.fulfill({json: {session, partitions, tests: []}});
  });
  await actorCalled(administrator).attemptsTo(setup(coordinator.url, coordinator.admin), signIn(coordinator.url, coordinator.admin),
    open(coordinator.url, 'session/sess-origin/waterfall'));
  const bars = page.locator('.waterfall-bar');
  const timing = page.getByRole('region', {name: 'Partition timing'});
  await bars.filter({hasText: 'retried'}).filter({hasText: 'COMPLETED'}).click();
  await it.expect(timing).toContainText('Coordinator elapsed 2.0s');
  await it.expect(timing).toContainText('Bytes from coordinator: 0 · Downloads: 0 · Worker cache hits: 12');
  await it.expect(timing).toContainText('This attempt reused the worker JVM.');
  await it.expect(timing).toContainText('Sum of individual test durations: 1.3s');
  await it.expect(timing.locator('.partition-phase').filter({hasText: 'Unattributed'})).toContainText('620ms');
  await page.locator('.modal-header button').click();
  await bars.filter({hasText: 'managed'}).click();
  await it.expect(timing).toContainText('Coordinator elapsed 3.0s');
  await it.expect(timing).toContainText('Bytes from coordinator: 2,048 · Downloads: 2 · Worker cache hits: 3');
  await it.expect(timing.locator('.partition-phase').filter({hasText: 'Executor / JVM startup'})).toContainText('111ms');
  await it.expect(page.locator('.modal-header')).toContainText('GitHub Actions');
  await page.locator('.modal-header button').click();
  await bars.filter({hasText: 'LOST'}).click();
  await it.expect(timing).toContainText('Coordinator elapsed 1.0s');
  await it.expect(timing).toContainText('Bytes from coordinator: unavailable');
  await it.expect(timing.locator('.partition-phase').filter({hasText: 'Executor / JVM startup'})).toContainText('Unavailable');
});
