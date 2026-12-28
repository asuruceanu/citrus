import { jest } from '@jest/globals';

const internal = { 'citrus-worker': 'true', 'citrus.workspace.v1': 'true', 'citrus.workspace.runner.v1': 'true' };
const visible = { jdk: '21', docker: 'true' };

async function openDashboard(hash, responses) {
  history.replaceState(null, '', hash);
  const saved = [];
  const results = {
    '/api/setup/status': true,
    '/api/account': { email: 'owner@example.org', authorities: ['ROLE_ADMIN'] },
    '/api/auth/info': { registration: { enabled: false } },
    ...responses,
  };
  global.fetch = jest.fn(async (path, options) => {
    if (options?.method === 'PUT') {
      saved.push(JSON.parse(options.body));
      Object.assign(results[path].pool, saved.at(-1));
      return { ok: true, status: 200, json: async () => results[path].pool, text: async () => JSON.stringify(results[path].pool) };
    }
    const data = results[path] ?? [];
    return { ok: true, status: 200, json: async () => data, text: async () => JSON.stringify(data) };
  });
  global.EventSource = class { addEventListener() {} close() {} };
  await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
  await jest.advanceTimersByTimeAsync(0);
  return saved;
}

function pool(overrides = {}) {
  return { poolId: 'pool-1', displayName: 'Local Docker', capabilities: { ...internal, ...visible }, connectedWorkers: 0,
    busyWorkers: 0, idleWorkers: 0, splitAheadWorkers: 0, provisioningRevision: null, ...overrides };
}

const poolPage = saved => ({
  '/api/v1/agent-pools': [saved],
  '/api/v1/agent-pools/pool-1': { pool: saved, registrationKeys: [] },
});
const tags = root => [...root.querySelectorAll('.tag')].map(tag => tag.firstElementChild
  ? tag.querySelector('button').getAttribute('aria-label').replace('Remove ', '') : tag.textContent.trim());
const editor = () => document.querySelector('#pool-editor .capability-editor');

async function add(text) {
  const input = document.querySelector('#pool-capabilities');
  input.value = text;
  input.dispatchEvent(new Event('input', { bubbles: true }));
  [...editor().querySelectorAll('button')].find(button => button.textContent === 'Add').click();
  await jest.advanceTimersByTimeAsync(0);
}

async function save() {
  document.querySelector('#pool-editor').dispatchEvent(new Event('submit', { bubbles: true, cancelable: true }));
  await jest.advanceTimersByTimeAsync(0);
}

beforeEach(() => jest.resetModules());
afterEach(() => { window.dispatchEvent(new Event('pagehide')); });

test('the pool form hides saved internal labels and keeps them on save', async () => {
  const saved = await openDashboard('#pools/pool-1', poolPage(pool()));
  expect(tags(editor())).toEqual(['jdk=21', 'docker=true']);
  await add('team=payments');
  await save();
  expect(saved).toHaveLength(1);
  expect(saved[0].capabilities).toEqual({ ...internal, ...visible, team: 'payments' });
});

test('the pool form shows an internal label that the user changes', async () => {
  await openDashboard('#pools/pool-1', poolPage(pool()));
  await add('citrus.workspace.v1=false');
  expect(tags(editor())).toEqual(['citrus.workspace.v1=false', 'jdk=21', 'docker=true']);
});

test('the read-only capabilities of an on-demand pool leave out internal labels', async () => {
  await openDashboard('#pools/pool-1', poolPage(pool({ provisioningRevision: 1, providerId: 'github-actions' })));
  expect(tags(editor())).toEqual(['jdk=21', 'docker=true']);
});

test('the pool list leaves out internal labels', async () => {
  await openDashboard('#pools', poolPage(pool()));
  expect(tags(document.querySelector('.agent-pool-table'))).toEqual(['jdk=21', 'docker=true']);
});

test('a partition leaves out internal labels of every version', async () => {
  const session = { sessionId: 'sess-1', status: 'PASSED', startedAt: Date.now(), totalTests: 0 };
  const partition = { partitionId: 'part-1', state: 'COMPLETED', attempt: 1, workerId: 'worker-1', workUnitKeys: [],
    requiredCapabilities: { jdk: '>=21', 'citrus.workspace.runner.v1': 'true', 'citrus.workspace.future.v7': 'true' } };
  await openDashboard('#session/sess-1/waterfall', {
    '/api/v1/sessions?limit=500&completeGroups=true': [session],
    '/api/v1/sessions/sess-1': { session, partitions: [partition], tests: [] },
  });
  const row = document.querySelector('.partition-link').closest('tr');
  expect(row.textContent).toContain('jdk=>=21');
  expect(row.textContent).not.toContain('citrus.workspace');
});
