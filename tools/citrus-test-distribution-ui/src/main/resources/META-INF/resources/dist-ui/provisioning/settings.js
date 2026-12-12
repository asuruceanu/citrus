// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { originIcon, originLabel } from './origins.js';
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

export function draftBinding(provider, stored = {}, capabilities = {}) {
  const config = stored.configuration || {};
  return {
    providerId: provider?.id || config.providerId || '',
    capabilities: {...(config.capabilities || capabilities)},
    settings: Object.fromEntries((provider?.fields || []).map(f => [f.key, config.settings?.[f.key] ?? f.defaultValue ?? ''])),
    maxSlotsPerWorker: Number(config.settings?.maxSlotsPerWorker ?? 1),
    maxConcurrentWorkers: config.maxConcurrentWorkers ?? '', registrationTimeoutMs: config.registrationTimeoutMs ?? 600000,
    expectedRevision: stored.revision || 0
  };
}

const capabilityRejections = [/reported by the worker image/, /capability/i];

// The field a coordinator rejection of a provisioning save belongs to, or null when it concerns the whole configuration.
export function fieldError(message = '') {
  if (/^maxSlotsPerWorker must be/.test(message)) return 'maxSlotsPerWorker';
  return capabilityRejections.some(pattern => pattern.test(message)) ? 'capabilities' : null;
}

export function editor(state, providers, redraw, check, submit, back, cancel, renderCapabilities) {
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
  function control(key, label, description, render) {
    const id = 'provisioning-' + key.replace(/\./g, '-');
    const error = state.errors?.[key];
    const attrs = {id, name:key, class:'search-input', disabled:!writable, 'data-focus-id':id,
      'aria-invalid':error ? 'true' : undefined, 'aria-describedby':id + (error ? '-error' : '-help')};
    return html`<div class="provisioning-control">
      <div class="help-line"><label for=${id}>${label}</label>
        <span class="field-tip"><button type="button" aria-label=${'Help for ' + label}
          aria-describedby=${id + '-help'} data-focus-id=${id + '-tip'}
          onFocus=${e => { delete e.target.dataset.dismissed; }}
          onClick=${e => { delete e.target.dataset.dismissed; e.target.focus(); }}
          onKeyDown=${e => { if (e.key === 'Escape') e.target.dataset.dismissed = 'true'; }}>?</button>
          <span role="tooltip" id=${id + '-help'}>${description}</span></span></div>
      ${render(attrs)}
      ${error ? html`<small class="field-error" id=${id + '-error'}>${error}</small>` : null}
    </div>`;
  }
  function field(f) {
    if (!supported.has(f.control)) return null;
    const value = binding.settings[f.key];
    const change = event => { reset(); binding.settings[f.key] = event.target.value; };
    return control(f.key, f.label, f.help, attrs =>
      f.control === 'choice' || f.control === 'toggle' ? html`<select ...${attrs} required=${f.required} onChange=${change}>
        ${(f.control === 'toggle' ? ['false','true'] : f.choices).map(choice =>
          html`<option value=${choice} selected=${choice === value}>${choice}</option>`)}
      </select>` : html`<input ...${attrs} required=${f.required} type=${f.control === 'number' ? 'number' : 'text'}
        min=${f.constraints?.min} max=${f.constraints?.max} value=${value} onInput=${change}/>`);
  }
  const editing = Boolean(state.saved);
  const fields = provider?.fields || [];
  const initialFields = fields.filter(f => editing || f.required);
  const optionalFields = editing ? [] : fields.filter(f => !f.required && supported.has(f.control));
  const identity = originLabel([binding.providerId]);
  return html`<section class="card pool-wizard">
    ${editing ? html`<div class="card-header"><h2 class="card-title">Configure provisioning</h2></div>` : null}
    <form class="card-body dashboard-form provisioning-form" onSubmit=${e => { e.preventDefault(); if (writable && !state.busy) submit(); }}>
      <fieldset class="provisioning-fields" disabled=${Boolean(state.busy)}><legend>Provider connection</legend>
      ${editing ? html`<strong class="provider-identity">${originIcon(identity)} ${provider?.displayName || identity} · On demand</strong>` :
        control('providerId','Provider','Service that starts workers for this pool.',attrs => html`<div class="provider-select">
        ${originIcon(identity)}<select ...${attrs} disabled=${false} onChange=${e => {
          reset(); state.binding = draftBinding(providers.find(p => p.id === e.target.value),
            {configuration:{capabilities:binding.capabilities}}); redraw(); }}>
          ${providers.map(p => html`<option value=${p.id} selected=${p.id === binding.providerId}>${p.displayName}</option>`)}
        </select></div>`)}
      ${!writable ? html`<p role="status">This provider configuration requires a compatible dashboard.</p>` : null}
      <div class="pool-grid">
      ${initialFields.filter(f => f.control !== 'credential-reference').map(field)}
      ${control('capabilities','Worker capabilities','Every worker this pool starts must report these, for example os=linux or team=payments. ' +
        'The worker image reports jdk and citrus.workspace.* itself. Declare docker when the workers\' launcher provides Docker.', attrs => renderCapabilities(binding, reset, attrs))}
      ${initialFields.filter(f => f.control === 'credential-reference').map(field)}
      </div>
      ${optionalFields.length ? html`<details class="pool-scheduling" open=${state.optionalOpen || optionalFields.some(f => state.errors?.[f.key])}
        onToggle=${e => { if (e.currentTarget.isConnected) state.optionalOpen = e.currentTarget.open; }}>
        <summary>Optional provider settings</summary><div class="pool-grid">${optionalFields.map(field)}</div></details>` : null}
      </fieldset>
      <fieldset class="provisioning-fields" disabled=${Boolean(state.busy)}><legend>Worker limits</legend><div class="pool-grid">
      ${control('maxConcurrentWorkers','Maximum concurrent workers','Shared across builds, including a prewarmed worker.', attrs =>
        html`<input ...${attrs} type="number" required min="1" step="1" placeholder="Enter a limit" value=${binding.maxConcurrentWorkers}
          onInput=${e => { reset(); binding.maxConcurrentWorkers = e.target.value ? e.target.valueAsNumber : ''; }}/>`)}
      ${control('maxSlotsPerWorker','Execution slots per worker','Maximum partitions that can run concurrently on one runner.', attrs =>
        html`<select ...${attrs} onChange=${e => { reset(); binding.maxSlotsPerWorker = Number(e.target.value); }}>
          ${[1, 2].map(n => html`<option value=${n} selected=${n === binding.maxSlotsPerWorker}>${n}</option>`)}
        </select>`)}
      ${control('registrationTimeoutMs','Registration timeout (minutes)','Starts with the first remote submission.', attrs =>
        html`<input ...${attrs} type="number" required min="1" step="1"
          value=${binding.registrationTimeoutMs ? binding.registrationTimeoutMs / 60000 : ''}
          onInput=${e => { reset(); binding.registrationTimeoutMs = e.target.valueAsNumber * 60000; }}/>`)}
      </div></fieldset>
      ${state.checks?.length ? html`<ul aria-label="Configuration checks">${state.checks.map(check =>
        html`<li>${stages[check.stage] || check.stage} · ${outcomes[check.outcome] || check.outcome}</li>`)}</ul>` : null}
      <div role="status">${state.feedback || ''}</div><div class="dashboard-actions pool-footer">
        <button class="btn" type="button" disabled=${state.busy} onClick=${cancel}>Cancel</button>
        ${back ? html`<button class="btn" type="button" disabled=${state.busy} onClick=${back}>Back</button>` : null}
        <button class="btn" type="button" disabled=${!writable || state.busy} onClick=${e => { if (e.target.form.reportValidity()) check(); }}>Check configuration</button>
        <button class="btn btn-primary" type="submit" disabled=${!writable || state.busy}>${editing ? 'Save provisioning' : 'Create pool'}</button>
      </div>
    </form></section>`;
}
