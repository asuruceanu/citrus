/** Identity of a test within its session. Parameterized invocations can share a display name; their JUnit IDs differ. */
export function testIdentity(t) {
  const unit = t.workUnitKey || t.className || '';
  return t.uniqueId ? JSON.stringify([unit, t.uniqueId]) : JSON.stringify([unit, t.className, t.testName]);
}

/** As in Maven, one successful run is enough for a test that the build repeats. Otherwise the last run counts. */
function countsBefore(a, b) {
  const passes = a.status === 'PASSED';
  return passes === (b.status === 'PASSED') ? (a.rerun || 0) > (b.rerun || 0) : passes;
}

/**
 * The result that counts for each test, by the rules of the coordinator's session totals. Expects results in recording
 * order. A failed class setup is reported for the class; tests of that class that ran in a later rerun replace it. The
 * shares of a test factory report the factory and its class under the same id, and a rerun repeats all of them.
 */
export function countedResults(tests) {
  const counted = new Map();
  const runs = new Map();
  const failedContainers = new Map();
  const repeatedContainers = new Map();
  for (const result of tests) {
    const key = testIdentity(result);
    const rerun = result.rerun || 0;
    if (rerun > 0 && result.uniqueId) {
      for (let end = result.uniqueId.lastIndexOf('/['); end > 0; end = result.uniqueId.lastIndexOf('/[', end - 1)) {
        const id = result.uniqueId.slice(0, end);
        repeatedContainers.set(id, Math.max(rerun, repeatedContainers.get(id) || 0));
        for (const containerKey of failedContainers.get(id) || []) {
          const container = counted.get(containerKey);
          if (container?.status === 'FAILED' && (container.rerun || 0) < rerun) {
            counted.delete(containerKey);
            runs.delete(containerKey);
          }
        }
      }
    }
    if (result.status === 'FAILED' && result.uniqueId) {
      // It arrived after the tests of a later rerun had shown that the class or factory ran again.
      if (rerun < (repeatedContainers.get(result.uniqueId) || 0)) continue;
      if (!failedContainers.has(result.uniqueId)) failedContainers.set(result.uniqueId, new Set());
      failedContainers.get(result.uniqueId).add(key);
    }
    if (!runs.has(key)) runs.set(key, new Map());
    const latest = runs.get(key);
    const previous = latest.get(rerun);
    if (!previous || (result.attempt || 1) >= (previous.attempt || 1)) latest.set(rerun, result);
    counted.set(key, [...latest.values()].reduce((best, run) => countsBefore(run, best) ? run : best));
  }
  return [...counted.values()];
}

/** Names the run of a test: "#2" is the second attempt of its partition, "rerun 1" the first repetition by the build. */
export function runLabel(result) {
  const attempt = result.attempt || 1;
  if (!result.rerun) return `#${attempt}`;
  return `rerun ${result.rerun}${attempt > 1 ? ` #${attempt}` : ''}`;
}
