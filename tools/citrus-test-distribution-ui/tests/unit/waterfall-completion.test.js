import { jest } from '@jest/globals';

test('refreshes a stale startup waterfall when the session completes during its request', async () => {
  history.replaceState(null, '', '#session/sess-runtime/waterfall');
  const listPath = '/api/v1/sessions?limit=500&completeGroups=true';
  const detailPath = '/api/v1/sessions/sess-runtime';
  const session = { sessionId: 'sess-runtime', status: 'PASSED', startedAt: Date.now() };
  const detail = { session, partitions: [], tests: [] };
  const respond = data => ({
    ok: true, status: 200, json: async () => data, text: async () => JSON.stringify(data),
  });
  const startupDetail = Promise.withResolvers();
  let detailCalls = 0;
  global.fetch = jest.fn(async path => {
    if (path === listPath) return respond([session]);
    if (path === detailPath && ++detailCalls === 1) return startupDetail.promise;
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
    expect(detailCalls).toBe(1);
    startupDetail.resolve(respond({ ...detail, session: { ...session, status: 'RUNNING' } }));
    await jest.advanceTimersByTimeAsync(0);
    expect(detailCalls).toBe(2);
    expect(document.querySelector('.session-detail-header')?.textContent ?? document.body.textContent).toContain('PASSED');
  } finally {
    window.dispatchEvent(new Event('pagehide'));
  }
});
