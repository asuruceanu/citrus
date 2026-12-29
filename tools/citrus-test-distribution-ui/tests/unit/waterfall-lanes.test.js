import { jest } from '@jest/globals';

const start = Date.UTC(2026, 0, 1);
const partition = (partitionId, workerId, from, to, workerSlot, moduleName = 'module') => ({
  partitionId, workerId, workerSlot, attempt: 1, state: 'COMPLETED', moduleName, workUnits: [],
  startedAt: start + from, finishedAt: start + to,
});

async function waterfall(partitions, otherShardPartitions = [], showOtherShards = false) {
  jest.resetModules();
  document.body.innerHTML = '<div id="app"></div>';
  history.replaceState(null, '', '#session/sess-slots/waterfall');
  const session = { sessionId: 'sess-slots', status: 'PASSED', startedAt: start, finishedAt: start + 10_000 };
  const respond = data => ({
    ok: true, status: 200, json: async () => data, text: async () => JSON.stringify(data),
  });
  global.fetch = jest.fn(async path => respond({
    '/api/setup/status': true,
    '/api/account': { email: 'viewer@example.org', authorities: ['ROLE_MEMBER'] },
    '/api/auth/info': { registration: { enabled: false } },
    '/api/v1/sessions?limit=500&completeGroups=true': [session],
    '/api/v1/sessions/sess-slots': { session, partitions, tests: [], otherShardPartitions },
  }[path] ?? []));
  global.EventSource = class {
    addEventListener() {}
    close() {}
  };
  try {
    await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
    await jest.advanceTimersByTimeAsync(0);
    const checkbox = () => document.querySelector('[data-focus-id="waterfall-other-shards"]');
    if (showOtherShards) checkbox().click();
    await jest.advanceTimersByTimeAsync(0);
    return {
      checkbox: checkbox()?.checked,
      labels: [...document.querySelectorAll('.waterfall-worker-label')]
        .map(label => label.getAttribute('aria-label').split(' · ').slice(0, 2).join(' · ')),
      otherShards: [...document.querySelectorAll('.waterfall-other-shard')].map(bar => bar.getAttribute('aria-label')),
      bars: [...document.querySelectorAll('.waterfall-other-shard text')].map(text => text.textContent),
      legend: [...document.querySelectorAll('.waterfall-legend')].map(row => row.textContent).join(' '),
      gaps: [...document.querySelectorAll('.waterfall-idle-gap')].map(gap => gap.getAttribute('aria-label')),
      note: document.querySelector('.waterfall-slot-note')?.textContent ?? '',
    };
  } finally {
    window.dispatchEvent(new Event('pagehide'));
  }
}

test('shows the recorded slot even when no other partition of the session overlaps', async () => {
  const { labels, note } = await waterfall([
    partition('p1', 'worker-1', 0, 1000, 2),
    partition('p2', 'worker-2', 0, 1000, 1),
    partition('p3', 'worker-2', 2000, 3000, 2),
  ]);
  expect(labels).toEqual(['worker-1 · Slot 2', 'worker-2 · Slot 1', 'worker-2 · Slot 2']);
  expect(note).not.toContain('inferred');
});

test('infers the slots of a session from before they were recorded', async () => {
  const { labels, legend, note } = await waterfall([
    partition('p1', 'worker-1', 0, 2000),
    partition('p2', 'worker-1', 1000, 3000),
    partition('p3', 'worker-2', 0, 1000),
  ]);
  expect(labels.slice(0, 2)).toEqual(['worker-1 · Slot 1', 'worker-1 · Slot 2']);
  expect(labels[2]).not.toContain('Slot');
  expect(legend).not.toContain('another group');
  expect(note).toContain('inferred');
});

test('marks the time between two modules without calling it build time', async () => {
  const { checkbox, gaps } = await waterfall([
    partition('p1', 'worker-1', 0, 1000, 1, 'first'),
    partition('p2', 'worker-1', 6000, 7000, 1, 'second'),
  ]);
  expect(gaps).toEqual(['No worker job in this session · first → second · 5.0s']);
  expect(document.body.textContent).not.toContain('Maven build time');
  expect(checkbox).toBeUndefined();
});

test('shows what other shards ran on the workers of this session', async () => {
  const other = (workerId, from, to, workerSlot) => ({
    ...partition('other', workerId, from, to, workerSlot, 'module-b'), sessionId: 'sess-other', projectName: 'shard-b',
  });
  const own = [partition('p1', 'worker-1', 0, 4000, 1)];
  const others = [
    other('worker-1', 1000, 3000, 2),
    other('worker-2', 0, 1000, 1),
    other('worker-1', -5000, -1000, 2),
  ];
  const initial = await waterfall(own, others);
  expect(initial.checkbox).toBe(false);
  expect(initial.labels).toEqual(['worker-1 · Slot 1']);
  expect(initial.otherShards).toEqual([]);
  expect(initial.legend).not.toContain('another group');

  const { checkbox, labels, otherShards, bars, legend, note } = await waterfall(own, others, true);
  expect(checkbox).toBe(true);
  expect(labels).toEqual(['worker-1 · Slot 1', 'worker-1 · Slot 2']);
  expect(otherShards).toHaveLength(1);
  expect(otherShards[0]).toContain('shard-b · module-b');
  expect(bars).toEqual(['Busy: shard-b']);
  expect(legend).toContain('Busy with another group');
  expect(note).toContain('Grey means the worker was busy');
});
