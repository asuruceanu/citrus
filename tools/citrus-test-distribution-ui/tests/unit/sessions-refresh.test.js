import { jest } from '@jest/globals';

test('a quiet live connection updates running session counts and stops polling after completion', async () => {
  history.replaceState(null, '', '#sessions');
  const sessionsPath = '/api/v1/sessions?limit=500&completeGroups=true';
  const session = {
    sessionId: 'live-session', status: 'RUNNING', startedAt: Date.now(),
    passedTests: 1, failedTests: 0, skippedTests: 0, totalTests: 3,
  };
  const responses = {
    '/api/setup/status': true,
    '/api/account': { email: 'viewer@example.org', authorities: ['ROLE_MEMBER'] },
    '/api/auth/info': { registration: { enabled: false } },
    '/api/v1/workers': [],
    [sessionsPath]: [session],
  };
  global.fetch = jest.fn(async path => {
    const data = JSON.stringify(responses[path] ?? []);
    return { ok: true, status: 200, json: async () => JSON.parse(data), text: async () => data };
  });
  let stream;
  global.EventSource = class {
    constructor() { stream = this; }
    addEventListener() {}
    close() {}
  };
  const results = () => document.querySelector('#session-results tbody').textContent;
  const requests = path => global.fetch.mock.calls.filter(([url]) => url === path).length;

  await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
  await jest.advanceTimersByTimeAsync(0);
  stream.onopen();
  await jest.advanceTimersByTimeAsync(200);
  expect(results()).toContain('1✓');
  const initialWorkerRequests = requests('/api/v1/workers');

  session.passedTests = 2;
  await jest.advanceTimersByTimeAsync(4000);
  expect(results()).toContain('2✓');

  session.passedTests = 3;
  session.status = 'PASSED';
  await jest.advanceTimersByTimeAsync(4000);
  expect(results()).toContain('3✓');
  expect(results()).toContain('PASSED');
  const completedRequests = requests(sessionsPath);
  await jest.advanceTimersByTimeAsync(12000);
  expect(requests(sessionsPath)).toBe(completedRequests);
  expect(requests('/api/v1/workers')).toBe(initialWorkerRequests);
  window.dispatchEvent(new Event('pagehide'));
});
