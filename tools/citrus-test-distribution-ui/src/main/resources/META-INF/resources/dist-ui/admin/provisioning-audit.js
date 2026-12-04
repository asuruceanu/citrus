// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { html } from '../vendor/htm-mini.js';
import { layout, message } from '../auth/forms.js';

function label(code) {
  return code ? code[0] + code.slice(1).toLowerCase().replaceAll('_', ' ') : '';
}

export async function mount(root, {api}) {
  const list = html`<div aria-live="polite"></div>`;
  let offset = 0;
  let version = 0;
  const url = '/api/v1/provisioning/audit';
  const form = html`<form class="dashboard-form">
    <label>Request ID<input class="search-input" name="requestId"/></label>
    <label>Pool ID<input class="search-input" name="poolId"/></label>
    <label>Session ID<input class="search-input" name="sessionId"/></label>
    <label>Outcome<select name="outcome"><option value="">All outcomes</option>
      ${['PASSED','FAILED','WAITING','SKIPPED'].map(v => html`<option>${v}</option>`)}</select></label>
    <button class="btn" type="submit">Filter</button></form>`;
  async function operationHistory(entry, details) {
    const history = details.querySelector('ol');
    if (!details.open || history.dataset.loading || history.dataset.complete) return;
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
      let after = 0;
      while (details.open) {
        const events = await api(url + '/' + encodeURIComponent(entry.id) + '?after=' + after + '&limit=100');
        for (const event of events) {
          if (!firstFailure && event.outcome === 'FAILED') firstFailure = event;
          history.append(html`<li data-reservation=${event.reservationId || ''}><details><summary>
            <time>${new Date(event.occurredAt).toLocaleString()}</time> · ${event.reservationId || label(event.source)} · ${label(event.step)} · ${label(event.outcome)}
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
      if (firstFailure) {
        const hint = ({REGISTRATION_TIMEOUT:'Check the worker queue and registration deadline.', ACCESS_DENIED:'Check the saved credential and repository access.',
          IDENTITY_UNVERIFIED:'Check the workflow ref and run identity.'})[firstFailure.diagnostic] || 'Inspect the first failed step and its source.';
        details.querySelector('.first-failure').textContent = 'First failure · ' + firstFailure.step + ' · ' + hint;
      }
    } catch (error) { message(root, error.message); } finally {
      delete history.dataset.loading;
      if (history.dataset.reload) {
        delete history.dataset.reload;
        delete history.dataset.complete;
        await operationHistory(entry, details);
      }
    }
  }
  async function refresh() {
    const current = ++version;
    const query = new URLSearchParams({offset,limit:50});
    for (const [key,value] of new FormData(form)) if (value) query.set(key,value.trim());
    try {
      const entries = await api(url + '?' + query);
      if (current !== version) return;
      list.replaceChildren(...entries.map(entry => html`<details class="card" onToggle=${e => operationHistory(entry,e.currentTarget)}>
        <summary>${entry.kind} · ${entry.id} · Requested ${entry.requested} · Registered ${entry.registered}</summary>
        <p>Pool ${entry.poolId} · ${entry.initiator} · ${entry.sessionId || ''}</p><p class="first-failure"></p><div class="reservation-list"></div><ol></ol></details>`));
      if (!entries.length) list.append(html`<p>No matching provisioning operations.</p>`);
      if (offset) list.append(html`<button class="btn" onClick=${() => {offset -= 50; refresh();}}>Previous</button>`);
      if (entries.length === 50) list.append(html`<button class="btn" onClick=${() => {offset += 50; refresh();}}>Next</button>`);
    } catch (error) { message(root,error.message); }
  }
  form.onsubmit = e => { e.preventDefault(); offset=0; refresh(); };
  layout(root,'Provisioning audit',html`<div>${form}${list}</div>`);
  await refresh();
}
