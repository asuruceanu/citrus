import { it } from './fixtures/coordinator.fixture';
import { serveRetryOrigins } from './fixtures/worker-provisioning.fixture';
import { administrator } from './actors';
import { setup, signIn } from './tasks/accounts';

it('shows a dash for unavailable Git metadata and preserves a supplied branch or commit', async ({coordinator: c, actorCalled, page}) => {
  const admin = actorCalled(administrator);
  await admin.attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  for (const [git, expected] of [
    [{gitBranch: 'unknown', gitCommit: 'unknown'}, 'Branch — · Commit —'],
    [{gitBranch: '  ', gitCommit: 'abcdef123456'}, 'Branch — · Commit abcdef123456'],
    [{gitBranch: 'feature/unknown'}, 'Branch feature/unknown · Commit —'],
  ] as const) {
    await serveRetryOrigins(page, git);
    await page.goto(c.url + '/ui/index.html#session/sess-origin/waterfall');
    await page.reload();
    await it.expect(page.getByText(expected, {exact: false})).toBeVisible();
  }
});
