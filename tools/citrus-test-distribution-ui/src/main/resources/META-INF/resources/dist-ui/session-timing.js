export function sessionTiming(session, partitions, submittedAt, now = Date.now()) {
  const live = session.status === 'RUNNING';
  const opened = session.startedAt;
  const end = session.finishedAt || (live ? now : null);
  const active = p => p.state === 'RUNNING' || p.state === 'ASSIGNED';
  // Aborting a session also marks queued, never-assigned partitions as LOST.
  const assigned = partitions.filter(p => p.state !== 'PENDING'
    && !(p.state === 'LOST' && !p.workerId && !p.startedAt));
  const starts = assigned.map(p => p.startedAt);
  const first = starts.length && starts.every(t => t > 0) ? Math.min(...starts) : null;
  const waiting = live && !assigned.length && partitions.some(p => p.state === 'PENDING');
  const running = live && assigned.some(active);
  const finished = assigned.length && assigned.every(p => p.finishedAt >= p.startedAt && p.finishedAt > 0);
  const last = running ? end : finished ? Math.max(...assigned.map(p => p.finishedAt)) : null;
  const duration = (from, to) => from > 0 && to >= from ? to - from : null;
  const waitEnd = first || (waiting ? end : null);
  const phases = [];
  function phase(label, start, finish, color) {
    if (duration(start, finish) !== null && start >= opened && (!end || finish <= end)) {
      phases.push({ label, start, finish, color });
    }
  }
  phase('Before submission', opened, submittedAt, '#91a1b7');
  phase('Time to first assignment', submittedAt, waitEnd, '#fbbf24');
  phase('Partitions', first, last, '#10b981');
  if (!live) phase('Last partition end to session end', last, end, '#91a1b7');
  const total = duration(opened, end) ?? (!live && session.wallDurationMs > 0 ? session.wallDurationMs : null);
  return { opened, end, phases, total, wait: duration(submittedAt, waitEnd),
    execution: duration(first, last), waiting, running };
}
