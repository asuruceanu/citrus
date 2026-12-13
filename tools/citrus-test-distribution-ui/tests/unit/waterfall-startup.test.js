import { jest } from '@jest/globals';

test('renders a linked waterfall while dashboard lists are still loading', async () => {
  history.replaceState(null, '', '#session/sess-runtime/waterfall');
  const listPath = '/api/v1/sessions?limit=500&completeGroups=true';
  const detailPath = '/api/v1/sessions/sess-runtime';
  const session = { sessionId: 'sess-runtime', status: 'PASSED', startedAt: Date.now() };
  const detail = { session, partitions: [], tests: [] };
  const respond = data => ({
    ok: true, status: 200, json: async () => data, text: async () => JSON.stringify(data),
  });
  const dashboardLists = Promise.withResolvers();
  global.fetch = jest.fn(async path => {
    if (path === listPath || path === '/api/v1/workers') return dashboardLists.promise;
    return respond({
      '/api/setup/status': true,
      '/api/account': { email: 'viewer@example.org', authorities: ['ROLE_MEMBER'] },
      '/api/auth/info': { registration: { enabled: false } },
      [detailPath]: detail,
    }[path] ?? []);
  });
  global.EventSource = class {
    addEventListener() {}
    close() {}
  };

  try {
    await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
    await jest.advanceTimersByTimeAsync(0);
    expect(global.fetch.mock.calls.map(([path]) => path)).toEqual(expect.arrayContaining([
      listPath, '/api/v1/workers', detailPath,
    ]));
    expect(document.querySelector('#waterfall-heading')?.textContent).toContain('Worker Swimlane Gantt Waterfall');
    dashboardLists.resolve(respond([]));
    await jest.advanceTimersByTimeAsync(0);
    expect(global.fetch.mock.calls.filter(([path]) => path === detailPath)).toHaveLength(1);
  } finally {
    dashboardLists.resolve(respond([]));
    window.dispatchEvent(new Event('pagehide'));
  }
});
