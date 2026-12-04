// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { html } from '../vendor/htm-mini.js';

const supported = new Set(['text', 'number', 'choice', 'toggle', 'credential-reference']);

const stages = {
  CREDENTIAL_REFERENCE: 'Credential reference', AUTHENTICATION: 'Authentication', DESTINATION: 'Destination identity',
  EXECUTION_PERMISSION: 'Execution permission', EXECUTION_DEFINITION: 'Workflow access'
};
const outcomes = {PASSED: 'Passed', FAILED: 'Failed', UNVERIFIED: 'Unverified', SKIPPED: 'Skipped'};

export function editable(provider) {
  return provider?.version === 1 && !provider.fields.some(f => f.required && !supported.has(f.control));
}

export function draftBinding(provider, stored = {}) {
  const config = stored.configuration || {};
  return {
    providerId: provider?.id || config.providerId || '', runnerProfile: config.runnerProfile || Object.keys(provider?.profiles || {})[0] || '',
    settings: Object.fromEntries((provider?.fields || []).map(f => [f.key, config.settings?.[f.key] ?? f.defaultValue ?? ''])),
    maxConcurrentWorkers: config.maxConcurrentWorkers ?? 1, registrationTimeoutMs: config.registrationTimeoutMs ?? 600000,
    expectedRevision: stored.revision || 0
  };
}

export function editor(state, providers, redraw, check, submit, back) {
  const binding = state.binding;
  const provider = providers.find(p => p.id === binding.providerId);
  const writable = editable(provider);
  const reset = () => {
    const hadEvidence = Boolean(state.feedback || state.checks?.length);
    state.edited = true;
    state.feedback = '';
    state.checks = [];
    state.errors = {};
    if (hadEvidence) queueMicrotask(redraw);
  };
  function field(f) {
    if (!supported.has(f.control)) return null;
    const id = 'provisioning-' + f.key;
    const error = state.errors?.[f.key];
    const attrs = {id, name:f.key, required:f.required, disabled:!writable, 'aria-invalid':error ? 'true' : undefined,
      'aria-describedby':id + '-help', 'data-focus-id':id};
    const value = binding.settings[f.key];
    const change = event => { reset(); binding.settings[f.key] = event.target.value; };
    return html`<label class="dashboard-label">${f.label}
      ${f.control === 'choice' || f.control === 'toggle' ? html`<select ...${attrs} class="search-input" onChange=${change}>
        ${(f.control === 'toggle' ? ['false','true'] : f.choices).map(choice =>
          html`<option value=${choice} selected=${choice === value}>${choice}</option>`)}
      </select>` : html`<input ...${attrs} class="search-input" type=${f.control === 'number' ? 'number' : 'text'}
        min=${f.constraints?.min} max=${f.constraints?.max} value=${value} onInput=${change}/>`}
      <small id=${id + '-help'} class=${error ? 'field-error' : 'muted'}>${error || f.help}</small>
    </label>`;
  }
  return html`<section class="card"><div class="card-header"><h2 class="card-title">Worker provisioning</h2></div>
    <form class="card-body dashboard-form provisioning-form" onSubmit=${e => { e.preventDefault(); if (writable && !state.busy) submit(); }}>
      <fieldset class="provisioning-fields" disabled=${Boolean(state.busy)}><legend>Provider settings</legend>
      <label class="dashboard-label">Provider
        <select class="search-input" aria-describedby="provider-help" onChange=${e => { reset(); state.binding = {...draftBinding(providers.find(p =>
          p.id === e.target.value)), expectedRevision:binding.expectedRevision}; redraw(); }}>
          ${providers.map(p => html`<option value=${p.id} selected=${p.id === binding.providerId}>${p.displayName}</option>`)}
        </select><small id="provider-help">Service that starts workers for this pool.</small></label>
      ${!writable ? html`<p role="status">This provider configuration requires a compatible dashboard.</p>` : null}
      ${(provider?.fields || []).map(field)}
      <label class="dashboard-label">Runner profile<select class="search-input" required disabled=${!writable} onChange=${e => { reset(); binding.runnerProfile = e.target.value; }}>
        ${Object.keys(provider?.profiles || {}).map(p => html`<option selected=${p === binding.runnerProfile}>${p}</option>`)}
      </select><small>Capabilities guaranteed by each worker.</small></label>
      </fieldset><fieldset class="provisioning-fields" disabled=${Boolean(state.busy)}><legend>Worker limits</legend>
      <label class="dashboard-label">Maximum concurrent workers<input class="search-input" type="number" required disabled=${!writable} min="1" step="1"
        value=${binding.maxConcurrentWorkers} onInput=${e => { reset(); binding.maxConcurrentWorkers = e.target.valueAsNumber; }}/>
        <small>Shared by all builds using this pool.</small></label>
      <label class="dashboard-label">Registration timeout (minutes)<input class="search-input" type="number" required disabled=${!writable} min="1" step="1"
        value=${binding.registrationTimeoutMs / 60000} onInput=${e => { reset(); binding.registrationTimeoutMs = e.target.valueAsNumber * 60000; }}/>
        <small>Starts when the coordinator accepts the first remote submission.</small></label>
      </fieldset>
      ${state.checks?.length ? html`<ul aria-label="Configuration checks">${state.checks.map(check =>
        html`<li>${stages[check.stage] || check.stage} · ${outcomes[check.outcome] || check.outcome}</li>`)}</ul>` : null}
      <div role="status">${state.feedback || ''}</div><div class="dashboard-actions">
        ${back ? html`<button class="btn" type="button" onClick=${back}>Back</button>` : null}
        <button class="btn" type="button" disabled=${!writable || state.busy} onClick=${e => { if (e.target.form.reportValidity()) check(); }}>Check configuration</button>
        <button class="btn btn-primary" type="submit" disabled=${!writable || state.busy}>Save</button>
      </div>
    </form></section>`;
}
