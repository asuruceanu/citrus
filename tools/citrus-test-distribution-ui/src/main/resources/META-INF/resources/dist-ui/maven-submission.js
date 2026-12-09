// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { client } from './auth/client.js';
import { html } from './vendor/htm-mini.js';
import { originIcon, originLabel } from './provisioning/origins.js';

export function submissionButton(sessions, groupName) {
  const label = originLabel(sessions.map(session => session.submissionOrigin));
  const focusId = groupName ? 'submission-group-' + groupName : 'submission-' + sessions[0].sessionId;
  return html`<button class="ctd-origin submission-trigger" type="button" aria-haspopup="dialog"
    data-focus-id=${focusId} title="View Maven submission"
    aria-label=${'Maven submission · ' + label + ' · ' + (groupName || sessions[0].sessionId)}
    onClick=${event => {
      event.stopPropagation();
      openSubmission(sessions, focusId);
    }}>${originIcon(label)}${label}</button>`;
}

function rows(entries) {
  return html`<dl class="submission-rows">${entries.map(([name, value]) => html`<div>
    <dt>${name}</dt><dd>${value === '[hidden]' ? html`<em>Value hidden</em>` : value === '' ? html`<em>Empty value</em>` : value}</dd>
  </div>`)}</dl>`;
}

function details(session, snapshot) {
  const origin = originLabel([session.submissionOrigin]);
  const options = [];
  if (snapshot?.projects) options.push(['-pl', snapshot.projects]);
  if (snapshot?.noTransferProgress) options.push(['-ntp', 'Hide transfer progress']);
  const properties = Object.entries(snapshot?.properties || {}).sort(([a], [b]) => a.localeCompare(b));
  return html`<section class="submission-details">
    <div class="submission-context"><span>${originIcon(origin)}${origin}</span><code>${session.sessionId}</code></div>
    ${!snapshot || snapshot.workSubmissionId ? html`<p class="submission-note">${snapshot ? 'The Maven command line was not recorded. Showing test JVM properties from work submission ' + snapshot.workSubmissionId + '.' : 'Maven options and properties were not recorded for this session.'}</p>
      ${rows([['Project', session.projectName], ['Run group', session.runGroup], ['Modules run', session.modules?.join(', ')]]
        .filter(([, value]) => value))}` : null}
    ${snapshot ? html`
      ${options.length ? html`<h3>Maven options</h3>${rows(options)}` : null}
      <h3>${snapshot.workSubmissionId ? 'Test JVM properties' : 'User properties (-D)'}</h3>
      ${properties.length ? rows(properties.map(([key, value]) => ['-D' + key, value]))
        : html`<p class="submission-note">No user properties were recorded.</p>`}
      ${snapshot.truncated ? html`<p class="submission-note">Additional properties exceeded the recording limit.</p>` : null}` : null}
  </section>`;
}

function openSubmission(sessions, focusId) {
  const dialog = html`<dialog class="submission-dialog" aria-labelledby="submission-title">
    <header><h2 id="submission-title">Maven submission</h2>
      <button type="button" class="btn btn-sm" autofocus onClick=${() => dialog.close()}>Close</button></header>
    <div class="submission-body">
      ${sessions.length > 1 ? html`<label class="submission-selector">Shard
        <select onChange=${event => load(sessions[event.target.selectedIndex])}>
          ${sessions.map(session => html`<option>${session.projectName} · ${session.sessionId}</option>`)}
        </select></label>` : null}
      <div class="submission-result" aria-live="polite"></div>
    </div>
  </dialog>`;
  async function load(session) {
    const loading = html`<p class="submission-note">Loading Maven submission…</p>`;
    dialog.querySelector('.submission-result').replaceChildren(loading);
    try {
      const snapshot = await client.request('/api/v1/sessions/' + encodeURIComponent(session.sessionId) + '/maven-submission');
      if (loading.isConnected) loading.replaceWith(details(session, snapshot));
    } catch {
      if (loading.isConnected) loading.replaceWith(html`<p role="alert">Could not load Maven submission.
        <button type="button" class="btn btn-sm" onClick=${() => load(session)}>Retry</button></p>`);
    }
  }
  dialog.addEventListener('close', () => {
    if (!dialog.isConnected) return;
    dialog.remove();
    document.querySelector('[data-focus-id="' + CSS.escape(focusId) + '"]')?.focus();
  }, { once: true });
  document.body.append(dialog);
  dialog.showModal();
  load(sessions[0]);
}
