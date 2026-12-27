import { jest } from '@jest/globals';

test('shows a test that passed in a rerun as flaky, not as failed', async () => {
  history.replaceState(null, '', '#session/sess-rerun/tests');
  const session = { sessionId: 'sess-rerun', status: 'PASSED', startedAt: Date.now(), totalTests: 1, passedTests: 1,
    failedTests: 0, skippedTests: 0 };
  const run = { workUnitKey: 'pkg.OrderTest', className: 'pkg.OrderTest', testName: 'createsOrder()', attempt: 1,
    uniqueId: '[class:pkg.OrderTest]/[method:createsOrder()]', workerId: 'worker-1', durationMs: 5, endpoints: [] };
  const tests = [
    { ...run, id: 'first', partitionId: 'part-1', status: 'FAILED', flaky: false, rerun: 0, errorMessage: 'boom' },
    { ...run, id: 'second', partitionId: 'part-2', status: 'PASSED', flaky: true, rerun: 1 },
    { ...run, id: 'third', testName: 'other()', uniqueId: '[class:pkg.OrderTest]/[method:other()]', partitionId: 'part-1',
      status: 'PASSED', flaky: false, rerun: 0 },
    { ...run, id: 'fourth', testName: 'other()', uniqueId: '[class:pkg.OrderTest]/[method:other()]', partitionId: 'part-2',
      status: 'FAILED', flaky: true, rerun: 1 },
  ];
  const responses = {
    '/api/v1/sessions?limit=500&completeGroups=true': [session],
    '/api/v1/sessions/sess-rerun': { session, partitions: [], tests },
    '/api/setup/status': true,
    '/api/account': { email: 'viewer@example.org', authorities: ['ROLE_MEMBER'] },
    '/api/auth/info': { registration: { enabled: false } },
  };
  global.fetch = jest.fn(async path => {
    const data = responses[path] ?? [];
    return { ok: true, status: 200, json: async () => data, text: async () => JSON.stringify(data) };
  });
  global.EventSource = class {
    addEventListener() {}
    close() {}
  };

  try {
    await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
    await jest.advanceTimersByTimeAsync(0);
    const rows = [...document.querySelectorAll('tr.clickable-row')].filter(row => row.textContent.includes('createsOrder()'));
    expect(rows).toHaveLength(2);
    expect(rows.find(row => row.textContent.includes('part-2')).querySelector('.badge-flaky').textContent).toBe('FLAKY rerun 1');
    const recovered = [...document.querySelectorAll('.kpi-card')].find(card => card.textContent.includes('Flaky Recovered'));
    expect(recovered.querySelector('.kpi-value').textContent).toBe('1');

    [...document.querySelectorAll('a, button')].find(tab => tab.textContent.trim().startsWith('Failing Tests')).click();
    await jest.advanceTimersByTimeAsync(0);
    expect(document.body.textContent).toContain('Zero failing tests');
  } finally {
    window.dispatchEvent(new Event('pagehide'));
  }
});
