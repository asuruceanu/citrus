// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { html } from '../vendor/htm-mini.js';
import { message } from '../auth/forms.js';

function label(code) {
  return code ? code[0] + code.slice(1).toLowerCase().replaceAll('_', ' ') : '';
}

// Request one extra row to detect the last page without counting the entire audit log.
function pager(name, size, fetchPage, render, nextCursor = (_, start) => start + size) {
  const previous = html`<button type="button" class="btn">Previous</button>`;
  const next = html`<button type="button" class="btn">Next</button>`;
  const retry = html`<button class="btn" type="button" hidden>Retry</button>`;
  const status = html`<span role="status"></span>`;
  const nav = html`<nav class="audit-pager" aria-label=${name + ' pagination'}>${status}${retry}${previous}${next}</nav>`;
  let starts = [0];
  let page = 0;
  let following;
  let generation = 0;

  async function load(target, cursor) {
    const current = ++generation;
    previous.disabled = next.disabled = true;
    retry.hidden = true;
    try {
      const rows = await fetchPage(cursor, size + 1);
      if (current !== generation || !nav.isConnected) return;
      const visible = rows.slice(0, size);
      render(visible);
      page = target;
      starts[page] = cursor;
      following = rows.length > size ? nextCursor(visible, cursor) : undefined;
      status.textContent = visible.length
        ? `Page ${page + 1} · ${page * size + 1}–${page * size + visible.length} ${name.toLowerCase()}` : `0 ${name.toLowerCase()}`;
    } catch (error) {
      if (current === generation && nav.isConnected) {
        status.textContent = 'Could not load ' + name.toLowerCase() + '. ' + error.message;
        retry.hidden = false;
        retry.onclick = () => load(target, cursor);
      }
    } finally {
      if (current === generation) {
        previous.disabled = page === 0;
        next.disabled = following === undefined;
      }
    }
  }
  previous.onclick = () => load(page - 1, starts[page - 1]);
  next.onclick = () => load(page + 1, following);
  return { nav, reset: () => {
    starts = [0];
    page = 0;
    following = undefined;
    status.textContent = 'Loading…';
    return load(0, 0);
  }};
}

export async function mount(root, {api}) {
  const list = html`<aside class="audit-list" aria-label="Provisioning operations"></aside>`;
  const pane = html`<section class="card audit-detail" aria-live="polite"></section>`;
  let filters = new URLSearchParams();
  const reportError = error => message(root, error.message);
  const url = '/api/v1/provisioning/audit';
  const form = html`<form class="audit-tools">
    <label class="audit-search">Search operations<input class="search-input" type="search" name="q" aria-label="Search audit log" placeholder="Pool, session or request ID"/></label>
    <label>Outcome <select class="search-input" name="operationOutcome"><option value="">All outcomes</option>
      ${['PASSED','FAILED','WAITING'].map(v => html`<option value=${v}>${v === 'WAITING' ? 'In progress' : label(v)}</option>`)}</select></label>
    <button class="btn" type="submit">Search</button></form>`;
  function outcomeBadge(outcome, description = label(outcome)) {
    return html`<span class="audit-outcome" data-outcome=${outcome}>${description}</span>`;
  }
  function operationBadge(entry) {
    return entry.operationOutcome ? outcomeBadge(entry.operationOutcome, entry.operationOutcome === 'WAITING' ? 'In progress' : label(entry.operationOutcome)) : null;
  }
  function operationName(kind) {
    return ({VALIDATE:'Configuration check', DEMAND:'Worker startup', PREWARM:'Worker prewarm', CLEANUP:'Worker cleanup'})[kind] || label(kind);
  }
  function operationHistory(entry, details, button) {
    const path = url + '/' + encodeURIComponent(entry.id);
    const history = details.querySelector('ol');
    const panel = details.querySelector('.reservation-list');
    const choices = details.querySelector('select');
    const steps = pager('Steps', 25, (after, limit) => {
      const query = new URLSearchParams({after, limit});
      if (choices.value) query.set('reservationId', choices.value);
      return api(path + '?' + query);
    }, events => history.replaceChildren(...events.map(event => html`<li class="audit-step" data-reservation=${event.reservationId || ''}><details><summary>
            <strong>${label(event.step)}</strong> ${outcomeBadge(event.outcome)}
            <small>${new Date(event.occurredAt).toLocaleString()} · ${event.reservationId || label(event.source)}</small>
            </summary><p>Source · ${label(event.source)}</p><p>Attempt · ${event.attempt}</p>
            ${event.diagnostic ? html`<p>Diagnostic · ${label(event.diagnostic)}</p>` : null}
            ${event.relatedOperationId ? html`<p>Related request · ${event.relatedOperationId}</p>` : null}</details></li>`)),
      events => events.at(-1).sequence);
    const slots = pager('Reservations', 10, (offset, limit) =>
      api(path + '/reservations?' + new URLSearchParams({offset, limit})), reservations => {
      const selected = choices.value;
      const ids = new Set(reservations.map(r => r.id));
      if (selected) ids.add(selected);
      choices.replaceChildren(new Option('All reservations', ''), ...Array.from(ids, id => new Option(id, id)));
      choices.value = selected;
      choices.parentElement.hidden = !ids.size;
      panel.replaceChildren(...reservations.map(slot => html`<details class="audit-reservation"><summary><span class="mono">${slot.id}</span> <small>${label(slot.state)}</small></summary>
        <p>${slot.workerId ? 'Worker ' + slot.workerId : ''}${slot.handle ? ' · Run ' + slot.handle : ''}
        ${slot.previousReservationId ? ' · Replaces ' + slot.previousReservationId : ''}
        ${slot.firstInconclusiveAt != null ? ' · First inconclusive observation ' + new Date(slot.firstInconclusiveAt).toLocaleString() : ''}
        ${slot.nextRetryAt && slot.terminatedAt == null ? ' · Next check ' + new Date(slot.nextRetryAt).toLocaleString() : ''}
        ${slot.observedAt ? ' · Observed ' + new Date(slot.observedAt).toLocaleString() : ''}
        ${slot.terminatedAt == null ? html`<button class="btn" type="button" onClick=${async e => {
          const reconcile = e.currentTarget;
          reconcile.disabled = true;
          try {
            await api(url + '/reservations/' + encodeURIComponent(slot.id) + '/reconcile', 'POST', {});
            if (details.isConnected) select(entry, button);
          } catch (error) { reconcile.disabled = false; reportError(error); }
        }}>Reconcile</button>` : ''}</p></details>`));
    });
    choices.onchange = () => { history.replaceChildren(); steps.reset(); };
    panel.before(slots.nav);
    history.before(steps.nav);
    slots.reset();
    steps.reset();
    if (entry.operationOutcome === 'FAILED') {
      api(path + '?after=0&limit=1&outcome=FAILED').then(([firstFailure]) => {
        if (!firstFailure || !details.isConnected) return;
        const hint = ({REGISTRATION_TIMEOUT:'Check the worker queue and registration deadline.', ACCESS_DENIED:'Check the saved credential and repository access.',
          IDENTITY_UNVERIFIED:'Check the workflow ref and run identity.'})[firstFailure.diagnostic] || 'Inspect the first failed step and its source.';
        details.querySelector('.first-failure').textContent = 'First failure · ' + firstFailure.step + ' · ' + hint;
      }).catch(error => { if (details.isConnected) reportError(error); });
    }
  }
  function select(entry, button) {
    for (const other of list.querySelectorAll('[aria-pressed]')) other.setAttribute('aria-pressed', String(other === button));
    const detail = html`<div><div class="audit-title"><h2 tabindex="-1">${operationName(entry.kind)}</h2>${operationBadge(entry)}</div>
      <dl class="audit-facts">
        <div><dt>Request ID</dt><dd class="mono">${entry.id}</dd></div>
        <div><dt>Pool</dt><dd>${entry.poolId}</dd></div>
        ${entry.sessionId ? html`<div><dt>Session</dt><dd>${entry.sessionId}</dd></div>` : null}
        <div><dt>Initiator</dt><dd>${entry.initiator}</dd></div>
      </dl>
      <p class="audit-counts">Requested ${entry.requested} · Registered ${entry.registered}</p>
      <p class="first-failure" role="status"></p>
      <section class="audit-block"><h3>Reservations</h3><div class="reservation-list"></div></section>
      <section class="audit-block"><h3>Step history</h3>
        <label>Reservation <select class="search-input"><option value="">All reservations</option></select></label>
        <ol class="audit-timeline"></ol></section></div>`;
    pane.replaceChildren(detail);
    operationHistory(entry, detail, button);
    if (window.matchMedia('(max-width: 740px)').matches) {
      pane.scrollIntoView({ block: 'start' });
      detail.querySelector('h2').focus({ preventScroll: true });
    }
  }
  const operations = pager('Operations', 20, (offset, limit) => {
    const query = new URLSearchParams(filters);
    query.set('offset', offset);
    query.set('limit', limit);
    return api(url + '?' + query);
  }, entries => {
    message(root,'');
    list.replaceChildren();
    pane.hidden = !entries.length;
    pane.replaceChildren(html`<p class="empty-state">Select an operation to view its history.</p>`);
    for (const entry of entries) {
      const button = html`<button class="audit-case" type="button" aria-pressed="false">
        <strong>${operationName(entry.kind)}</strong>${operationBadge(entry)}
        <span class="audit-request-id" title=${entry.id}>${entry.id}</span>
        <small>${entry.poolId} · ${entry.sessionId || entry.initiator}</small>
        ${entry.createdAt != null ? html`<time>${new Date(entry.createdAt).toLocaleString()}</time>` : null}</button>`;
      button.onclick = () => select(entry,button);
      list.append(button);
    }
    if (!entries.length) {
      pane.replaceChildren();
      list.append(html`<p class="empty-state">No matching provisioning operations.</p>`);
    }
  });
  form.onsubmit = e => {
    e.preventDefault();
    filters = new URLSearchParams();
    for (const [key, value] of new FormData(form)) if (value.trim()) filters.set(key, value.trim());
    list.replaceChildren();
    pane.replaceChildren();
    operations.reset();
  };
  form.elements.operationOutcome.onchange = () => form.requestSubmit();
  root.replaceChildren(html`<section class="audit-page">${root.settingsNav}<header><h1 class="page-title">Provisioning audit log</h1>
    <p class="page-subtitle">Connection checks, worker requests and cleanup across pools.</p></header>
    ${form}<p role="alert" class="account-message"></p><div class="audit-workspace"><section class="card audit-index"><h2>Operations</h2>${operations.nav}${list}</section>${pane}</div></section>`);
  await operations.reset();
}
