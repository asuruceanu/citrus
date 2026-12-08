/*
 * Copyright the original author or authors.
 * Licensed under the Apache License, Version 2.0.
 */
import assert from 'node:assert/strict';
import { partitionTiming, individualTestDurationNote, renderPartitionTiming } from '../../src/main/resources/META-INF/resources/dist-ui/partition-timing.js';

const attempt = {startedAt: 100, finishedAt: 200, timing: {
  downloadMs: 0, preparationMs: 30, executorStartupMs: 0, reusedJvm: true,
  junitStartupMs: 10, executionMs: 55, testSumMs: 82, reportingMs: 5, overlapMs: 10
}};

test('preserves elapsed, subtracts overlap from accounted time and excludes the test sum', () => {
  assert.deepEqual(partitionTiming(attempt), {elapsed: 100, unattributed: 10});
});

test('keeps measured zero and unavailable boundaries distinct', () => {
  assert.deepEqual(partitionTiming({...attempt, finishedAt: 190}), {elapsed: 90, unattributed: 0});
  assert.deepEqual(partitionTiming({...attempt, timing: undefined}), {elapsed: 100, unattributed: null});
  assert.deepEqual(partitionTiming({...attempt, finishedAt: 180}), {elapsed: 80, unattributed: null});
  assert.deepEqual(partitionTiming({...attempt, finishedAt: 0}), {elapsed: null, unattributed: null});
  assert.deepEqual(partitionTiming({...attempt, timing: {...attempt.timing, preparationMs: null}}),
    {elapsed: 100, unattributed: null});
});

test('preserves the recorded test sum for an older attempt without deriving elapsed from event receipt', () => {
  const tests = [{attempt: 2, status: 'STARTED', durationMs: 0},
    {attempt: 2, status: 'PASSED', durationMs: 20}, {attempt: 2, status: 'FAILED', durationMs: 15},
    {attempt: 1, status: 'PASSED', durationMs: 100}];
  assert.equal(individualTestDurationNote({attempt: 2}, tests), 'Sum of recorded individual test durations: 35ms');
  assert.equal(individualTestDurationNote({attempt: 3}, tests), 'Sum of individual test durations: Unavailable');
});

test('renders input counters, elapsed and test sum for a warm worker', () => {
  const p = {...attempt, timing: {...attempt.timing, downloadBytes: 0, downloads: 0, cacheHits: 11}};
  const view = renderPartitionTiming(p, []);
  expect(view.textContent).toContain('Bytes from coordinator: 0 · Downloads: 0 · Worker cache hits: 11');
  expect(view.textContent).toContain('This attempt reused the worker JVM.');
  expect(view.textContent).toContain('Sum of individual test durations: 82ms');
  expect(view.querySelector('.partition-timing-bar').children).toHaveLength(2);
  expect(renderPartitionTiming({startedAt: 100, finishedAt: 0}, []).textContent).toContain('Coordinator elapsed Unavailable');
});
