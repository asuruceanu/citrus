/** Identity of a test within its session. Parameterized invocations can share a display name; their JUnit IDs differ. */
export function testIdentity(t) {
  const unit = t.workUnitKey || t.className || '';
  return t.uniqueId ? JSON.stringify([unit, t.uniqueId]) : JSON.stringify([unit, t.className, t.testName]);
}

function replaces(result, previous) {
  const rerun = result.rerun || 0;
  const previousRerun = previous.rerun || 0;
  if (rerun === previousRerun) return (result.attempt || 1) >= (previous.attempt || 1);
  // As in Maven, one successful run is enough for a test that the build repeats.
  const passes = result.status === 'PASSED';
  return passes === (previous.status === 'PASSED') ? rerun > previousRerun : passes;
}

/**
 * The result that counts for each test, by the rules of the coordinator's session totals. Expects results in recording
 * order. A failed class setup is reported for the class; tests of that class that ran in a later rerun replace it.
 */
export function countedResults(tests) {
  const counted = new Map();
  const failedContainers = new Map();
  for (const result of tests) {
    const key = testIdentity(result);
    if ((result.rerun || 0) > 0 && result.uniqueId) {
      for (let end = result.uniqueId.lastIndexOf('/['); end > 0; end = result.uniqueId.lastIndexOf('/[', end - 1)) {
        const containerKey = failedContainers.get(result.uniqueId.slice(0, end));
        const container = counted.get(containerKey);
        if (container?.status === 'FAILED' && (container.rerun || 0) < result.rerun) counted.delete(containerKey);
      }
    }
    const previous = counted.get(key);
    if (!previous || replaces(result, previous)) counted.set(key, result);
    if (result.status === 'FAILED' && result.uniqueId) failedContainers.set(result.uniqueId, key);
  }
  return [...counted.values()];
}

/** Names the run of a test: "#2" is the second attempt of its partition, "rerun 1" the first repetition by the build. */
export function runLabel(result) {
  const attempt = result.attempt || 1;
  if (!result.rerun) return `#${attempt}`;
  return `rerun ${result.rerun}${attempt > 1 ? ` #${attempt}` : ''}`;
}
