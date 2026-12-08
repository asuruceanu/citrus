// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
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

function details(session) {
  const snapshot = session.mavenSubmission;
  const origin = originLabel([session.submissionOrigin]);
  const options = [];
  if (snapshot?.projects) options.push(['-pl', snapshot.projects]);
  if (snapshot?.noTransferProgress) options.push(['-ntp', 'Hide transfer progress']);
  const properties = Object.entries(snapshot?.properties || {}).sort(([a], [b]) => a.localeCompare(b));
  return html`<section class="submission-details">
    <div class="submission-context"><span>${originIcon(origin)}${origin}</span><code>${session.sessionId}</code></div>
    ${!snapshot ? html`<p class="submission-note">Maven options and properties were not recorded for this session.</p>
      ${rows([['Project', session.projectName], ['Run group', session.runGroup], ['Modules run', session.modules?.join(', ')]]
        .filter(([, value]) => value))}` : html`
      ${options.length ? html`<h3>Maven options</h3>${rows(options)}` : null}
      <h3>User properties <span>(-D)</span></h3>
      ${properties.length ? rows(properties.map(([key, value]) => ['-D' + key, value]))
        : html`<p class="submission-note">No user properties were recorded.</p>`}`}
  </section>`;
}

function openSubmission(sessions, focusId) {
  const dialog = html`<dialog class="submission-dialog" aria-labelledby="submission-title">
    <header><h2 id="submission-title">Maven submission</h2>
      <button type="button" class="btn btn-sm" autofocus onClick=${() => dialog.close()}>Close</button></header>
    <div class="submission-body">
      ${sessions.length > 1 ? html`<label class="submission-selector">Shard
        <select onChange=${event => dialog.querySelector('.submission-details').replaceWith(details(sessions[event.target.selectedIndex]))}>
          ${sessions.map(session => html`<option>${session.projectName} · ${session.sessionId}</option>`)}
        </select></label>` : null}
      ${details(sessions[0])}
    </div>
  </dialog>`;
  dialog.addEventListener('close', () => {
    dialog.remove();
    document.querySelector('[data-focus-id="' + CSS.escape(focusId) + '"]')?.focus();
  }, { once: true });
  document.body.append(dialog);
  dialog.showModal();
}
