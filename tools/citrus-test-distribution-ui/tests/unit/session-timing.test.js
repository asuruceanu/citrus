import { sessionTiming } from '../../src/main/resources/META-INF/resources/dist-ui/session-timing.js';

const closed = { status: 'PASSED', startedAt: 100000, finishedAt: 184898 };
const live = { ...closed, status: 'RUNNING', finishedAt: 0 };
const submitted = 103076;
const completed = { state: 'COMPLETED', startedAt: 143972, finishedAt: 165332, workerId: 'one' };

test('uses the full session axis and the elapsed span across workers', () => {
  const second = { ...completed, startedAt: 150000, finishedAt: 183759, workerId: 'two' };
  const timing = sessionTiming(closed, [second, completed], submitted);
  expect(timing).toMatchObject({ total: 84898, wait: 40896, execution: 39787 });
  expect(timing.phases.map(p => p.finish - p.start)).toEqual([3076, 40896, 39787, 1139]);
  expect(timing.phases.at(-1)).toMatchObject({
    label: 'Last partition end to session end', start: second.finishedAt, finish: closed.finishedAt,
  });
});

test('aborting queued work preserves the intervals measured on workers', () => {
  const aborted = { state: 'LOST', workerId: null, startedAt: 0, finishedAt: closed.finishedAt };
  expect(sessionTiming(closed, [aborted, completed], submitted)).toMatchObject({ wait: 40896, execution: 21360 });
});

test('only pending work accumulates a live wait', () => {
  expect(sessionTiming(live, [], submitted, 110000)).toMatchObject({ wait: null, execution: null });
  expect(sessionTiming(live, [{ state: 'PENDING' }], submitted, 110000)).toMatchObject({ wait: 6924, waiting: true });
  const active = { ...completed, state: 'ASSIGNED', finishedAt: 0 };
  expect(sessionTiming(live, [active], submitted, 150000)).toMatchObject({ wait: 40896, execution: 6028, running: true });
});

test('incomplete historical timestamps retain the recorded total without inventing boundaries', () => {
  const historical = { ...closed, finishedAt: 0, wallDurationMs: 84898 };
  const timing = sessionTiming(historical, [{ ...completed, startedAt: 0 }], null);
  expect(timing).toMatchObject({ total: 84898, phases: [], wait: null, execution: null });
});
