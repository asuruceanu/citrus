/*
 * Copyright the original author or authors.
 * Licensed under the Apache License, Version 2.0.
 */
import { html, formatMs } from './vendor/htm-mini.js';

const measured = value => Number.isFinite(value) && value >= 0;
const duration = value => measured(value) ? formatMs(value) : 'Unavailable';
const phaseKeys = ['downloadMs', 'preparationMs', 'executorStartupMs', 'junitStartupMs', 'executionMs', 'reportingMs'];

export function partitionTiming(p) {
  const elapsed = p.startedAt > 0 && p.finishedAt >= p.startedAt ? p.finishedAt - p.startedAt : null;
  const t = p.timing || {};
  const times = phaseKeys.map(key => t[key]);
  let unattributed = null;
  if (elapsed !== null && times.every(measured) && measured(t.overlapMs)) {
    const covered = times.reduce((sum, ms) => sum + ms, 0) - t.overlapMs;
    if (covered >= 0 && covered <= elapsed) unattributed = elapsed - covered;
  }
  return {elapsed, unattributed};
}

export function individualTestDurationNote(p, partitionTests) {
  if (measured(p.timing?.testSumMs)) return `Sum of individual test durations: ${duration(p.timing.testSumMs)}`;
  const finished = partitionTests.filter(t => t.attempt === p.attempt && t.status !== 'STARTED' && measured(t.durationMs));
  if (!finished.length) return 'Sum of individual test durations: Unavailable';
  const sum = finished.reduce((total, t) => total + t.durationMs, 0);
  return `Sum of recorded individual test durations: ${duration(sum)}`;
}

export function renderPartitionTiming(p, partitionTests) {
  const t = p.timing || {};
  const {elapsed, unattributed} = partitionTiming(p);
  const count = value => measured(value) ? value.toLocaleString() : 'unavailable';
  const phases = [
    ['Download inputs', t.downloadMs, '#60a5fa',
      `Bytes from coordinator: ${count(t.downloadBytes)} · Downloads: ${count(t.downloads)} · Worker cache hits: ${count(t.cacheHits)}`],
    ['Local file preparation', t.preparationMs, '#38bdf8', 'Prepare files for this attempt on the worker.'],
    ['Executor / JVM startup', t.executorStartupMs, '#818cf8',
      t.reusedJvm === true ? 'This attempt reused the worker JVM.' : 'Start the executor for this attempt.'],
    ['JUnit startup', t.junitStartupMs, '#c084fc', 'Initialize the launcher and discover tests up to the first test start.'],
    ['Test execution', t.executionMs, '#10b981',
      `First test start to last finish · ${individualTestDurationNote(p, partitionTests)}`],
    ['Reporting', t.reportingMs, '#fbbf24', 'Worker-side teardown and result preparation.'],
    ['Unattributed', unattributed, '#94a3b8', 'Coordinator elapsed time outside the measured phases.']
  ];
  // Concurrent phase durations cannot be drawn as disjoint parts of elapsed time.
  const segments = t.overlapMs > 0
    ? [['Measured time', elapsed - unattributed, '#60a5fa'], phases.at(-1)]
    : phases;
  return html`
    <section class="partition-timing" aria-label="Partition timing">
      <header><h3>Where the time went</h3><span>Coordinator elapsed <strong>${duration(elapsed)}</strong></span></header>
      ${elapsed > 0 && unattributed !== null ? html`
        <div class="partition-timing-bar" aria-hidden="true">${segments.filter(([, ms]) => ms > 0).map(([label, ms, color]) =>
          html`<span title=${label} style=${`background:${color};width:${100 * ms / elapsed}%`}></span>`)}</div>` : null}
      ${phases.map(([label, ms, color, note]) => html`
        <div class="partition-phase">
          <i aria-hidden="true" style=${`background:${color}`}></i>
          <div>${label}<small>${note}</small></div><strong>${duration(ms)}</strong>
        </div>`)}
      <small>Time shared by overlapping phases: ${duration(t.overlapMs)}</small>
      ${measured(p.inputPreparation?.waitMs) ? html`<small>Shared input wait: ${duration(p.inputPreparation.waitMs)}</small>` : null}
    </section>`;
}
