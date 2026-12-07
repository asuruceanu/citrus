// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { html } from '../vendor/htm-mini.js';
import { message } from '../auth/forms.js';

function label(code) {
  return code ? code[0] + code.slice(1).toLowerCase().replaceAll('_', ' ') : '';
}

export async function mount(root, {api}) {
  const list = html`<aside class="card audit-list" aria-label="Provisioning operations"></aside>`;
  const pane = html`<section class="card audit-detail" aria-live="polite"></section>`;
  let offset = 0;
  let version = 0;
  let selected;
  const url = '/api/v1/provisioning/audit';
  const form = html`<form class="audit-tools">
    <input class="search-input" type="search" name="q" aria-label="Search audit log" placeholder="Pool, session or request ID"/>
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
  async function operationHistory(entry, details) {
    const history = details.querySelector('ol');
    if (!details.isConnected || history.dataset.loading || history.dataset.complete) return;
    history.dataset.loading = 'true';
    history.replaceChildren();
    try {
      const reservations = await api(url + '/' + encodeURIComponent(entry.id) + '/reservations');
      const panel = details.querySelector('.reservation-list');
      panel.replaceChildren(...reservations.map(slot => html`<p>${slot.id} · ${slot.state}
        ${slot.workerId ? ' · Worker ' + slot.workerId : ''}${slot.handle ? ' · Run ' + slot.handle : ''}
        ${slot.previousReservationId ? ' · Replaces ' + slot.previousReservationId : ''}
        ${slot.firstInconclusiveAt != null ? ' · First inconclusive observation ' + new Date(slot.firstInconclusiveAt).toLocaleString() : ''}
        ${slot.nextRetryAt && slot.terminatedAt == null ? ' · Next check ' + new Date(slot.nextRetryAt).toLocaleString() : ''}
        ${slot.observedAt ? ' · Observed ' + new Date(slot.observedAt).toLocaleString() : ''}
        ${slot.terminatedAt == null ? html`<button class="btn" type="button" onClick=${async e => {
          e.currentTarget.disabled = true;
          try {
            await api(url + '/reservations/' + encodeURIComponent(slot.id) + '/reconcile', 'POST', {});
            delete history.dataset.complete;
            if (history.dataset.loading) {
              history.dataset.reload = 'true';
              return;
            }
            await operationHistory(entry, details);
          } catch (error) { message(root, error.message); }
        }}>Reconcile</button>` : ''}</p>`));
      let firstFailure;
      details.querySelector('.first-failure').textContent = '';
      let after = 0;
      while (details.isConnected) {
        const events = await api(url + '/' + encodeURIComponent(entry.id) + '?after=' + after + '&limit=100');
        for (const event of events) {
          if (!firstFailure && event.outcome === 'FAILED') firstFailure = event;
          history.append(html`<li class="audit-step" data-reservation=${event.reservationId || ''}><details><summary>
            <time>${new Date(event.occurredAt).toLocaleString()}</time> · ${event.reservationId || label(event.source)} · ${label(event.step)} ${outcomeBadge(event.outcome)}
            </summary><p>Source · ${label(event.source)}</p><p>Attempt · ${event.attempt}</p>
            ${event.diagnostic ? html`<p>Diagnostic · ${label(event.diagnostic)}</p>` : null}
            ${event.relatedOperationId ? html`<p>Related request · ${event.relatedOperationId}</p>` : null}</details></li>`);
        }
        if (events.length < 100) {
          history.dataset.complete = 'true';
          break;
        }
        after = events.at(-1).sequence;
      }
      if (reservations.length > 1) {
        const choices = html`<label>Reservation<select class="search-input"><option value="">All reservations</option>
          ${reservations.map(r => html`<option value=${r.id}>${r.id}</option>`)}</select></label>`;
        choices.onchange = event => {
          const id = event.target.value;
          for (const row of history.children) row.hidden = Boolean(id && row.dataset.reservation && row.dataset.reservation !== id);
        };
        panel.prepend(choices);
      }
      if (firstFailure && details.isConnected) {
        const hint = ({REGISTRATION_TIMEOUT:'Check the worker queue and registration deadline.', ACCESS_DENIED:'Check the saved credential and repository access.',
          IDENTITY_UNVERIFIED:'Check the workflow ref and run identity.'})[firstFailure.diagnostic] || 'Inspect the first failed step and its source.';
        details.querySelector('.first-failure').textContent = 'First failure · ' + firstFailure.step + ' · ' + hint;
      }
    } catch (error) { if (details.isConnected) message(root, error.message); } finally {
      delete history.dataset.loading;
      if (history.dataset.reload) {
        delete history.dataset.reload;
        delete history.dataset.complete;
        await operationHistory(entry, details);
      }
    }
  }
  function select(entry, button) {
    selected = entry.id;
    for (const other of list.querySelectorAll('[aria-pressed]')) other.setAttribute('aria-pressed', String(other === button));
    const detail = html`<div><div class="audit-title"><h2>${operationName(entry.kind)}</h2>${operationBadge(entry)}</div>
      <p class="mono">${entry.id}</p><p>${entry.poolId} · ${entry.initiator} ${entry.sessionId || ''}</p>
      <p>Requested ${entry.requested} · Registered ${entry.registered}</p>
      <p class="first-failure" role="status"></p><h3>Step history</h3>
      <div class="reservation-list"></div><ol class="audit-timeline"></ol></div>`;
    pane.replaceChildren(detail);
    operationHistory(entry, detail);
  }
  async function refresh() {
    const current = ++version;
    const query = new URLSearchParams({offset,limit:50});
    for (const [key,value] of new FormData(form)) if (value.trim()) query.set(key,value.trim());
    try {
      const entries = await api(url + '?' + query);
      if (current !== version) return;
      message(root,'');
      list.replaceChildren();
      pane.hidden = !entries.length;
      const active = entries.find(entry => entry.id === selected) || entries[0];
      for (const entry of entries) {
        const button = html`<button class="audit-case" type="button" aria-pressed="false">
          <strong>${operationName(entry.kind)}</strong><span>${entry.id}</span>
          <small>${entry.poolId} · ${entry.sessionId || entry.initiator}</small>
          ${operationBadge(entry)}
          ${entry.createdAt != null ? html`<time>${new Date(entry.createdAt).toLocaleString()}</time>` : null}</button>`;
        button.onclick = () => select(entry,button);
        list.append(button);
        if (entry === active) select(entry,button);
      }
      if (!entries.length) {
        pane.replaceChildren();
        list.append(html`<p class="empty-state">No matching provisioning operations.</p>`);
      }
      if (offset) list.append(html`<button class="btn" onClick=${() => {offset -= 50; refresh();}}>Previous</button>`);
      if (entries.length === 50) list.append(html`<button class="btn" onClick=${() => {offset += 50; refresh();}}>Next</button>`);
    } catch (error) { if (version === current) message(root,error.message); }
  }
  form.onsubmit = e => { e.preventDefault(); offset=0; refresh(); };
  form.elements.operationOutcome.onchange = () => form.requestSubmit();
  root.replaceChildren(html`<section class="audit-page">${root.settingsNav}<header><h1 class="page-title">Provisioning audit log</h1>
    <p class="page-subtitle">Connection checks, worker requests and cleanup across pools.</p></header>
    ${form}<p role="alert" class="account-message"></p><div class="audit-workspace">${list}${pane}</div></section>`);
  await refresh();
}
