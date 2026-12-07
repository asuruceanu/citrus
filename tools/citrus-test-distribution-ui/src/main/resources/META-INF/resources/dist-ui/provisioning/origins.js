// Copyright the original author or authors. Licensed under the Apache License, Version 2.0.
import { html } from '../vendor/htm-mini.js';

const names = new Map([['local','Local'], ['github-actions','GitHub Actions']]);

export function originLabel(origins) {
  const known = new Set(origins.filter(Boolean));
  if (!known.size) return 'Unknown';
  if (origins.some(value => !value)) return 'Origin incomplete';
  if (known.size > 1) return 'Mixed origins';
  const [key] = known;
  return names.get(key) || key;
}

export function originIcon(label, x = 0, y = 0) {
  let shape;
  switch (label) {
    case 'GitHub Actions':
      shape = html`<path fill="currentColor" d="M8 .3a8 8 0 0 0-2.53 15.59c.4.07.55-.17.55-.38v-1.49c-2.23.49-2.7-1.08-2.7-1.08-.36-.93-.89-1.18-.89-1.18-.73-.5.06-.49.06-.49.8.06 1.22.83 1.22.83.72 1.23 1.87.88 2.33.67.07-.52.28-.88.51-1.08-1.78-.2-3.65-.89-3.65-3.96 0-.87.31-1.59.82-2.15-.08-.2-.35-1.02.08-2.12 0 0 .67-.22 2.2.82a7.7 7.7 0 0 1 4 0c1.53-1.04 2.2-.82 2.2-.82.43 1.1.16 1.92.08 2.12.51.56.82 1.28.82 2.15 0 3.08-1.87 3.76-3.66 3.96.29.25.54.74.54 1.49v2.34c0 .21.15.46.55.38A8 8 0 0 0 8 .3Z"/>`;
      break;
    case 'Local':
      shape = html`<path d="M3 3h10v8H3z M1 13h14" fill="none" stroke="currentColor" stroke-width="1.5"/>`;
      break;
    case 'Mixed origins':
      shape = html`<path d="M2 4h3c3 0 3 8 6 8h3m-3-3 3 3-3 3 M2 12h3c3 0 3-8 6-8h3m-3-3 3 3-3 3" fill="none" stroke="currentColor"/>`;
      break;
    case 'No registered workers':
      shape = html`<path d="M2 2h5v5H2z M9 2h5v5H9z M2 9h5v5H2z M9 9h5v5H9z" fill="currentColor"/>`;
      break;
    case 'Unknown':
    case 'Origin incomplete':
      shape = html`<circle cx="8" cy="8" r="6.5" fill="none" stroke="currentColor"/><text x="8" y="11.5" text-anchor="middle" font-size="10" fill="currentColor">?</text>`;
      break;
    default:
      shape = html`<path d="M2 3h12v4H2z M2 9h12v4H2z" fill="none" stroke="currentColor"/>`;
  }
  return html`<svg aria-hidden="true" x=${x} y=${y} width="16" height="16" viewBox="0 0 16 16">${shape}</svg>`;
}

export function showHint(anchor, tip) {
  const bounds = anchor.getBoundingClientRect();
  tip.showPopover();
  const box = tip.getBoundingClientRect();
  tip.style.left = Math.max(8, Math.min(bounds.left, innerWidth - box.width - 8)) + 'px';
  tip.style.top = (bounds.top >= box.height + 8 ? bounds.top - box.height - 6 : bounds.bottom + 6) + 'px';
}

export function originHint(description) {
  function show(event) {
    const tip = document.getElementById('origin-hint');
    tip.textContent = description;
    showHint(event.currentTarget, tip);
  }
  const hide = () => document.getElementById('origin-hint')?.hidePopover();
  return {onMouseEnter:show, onFocus:show, onBlur:hide,
    onMouseLeave:event => { if (document.activeElement !== event.currentTarget) hide(); },
    onKeyDown:event => { if (event.key === 'Escape') hide(); }};
}

export function originIndicator(origins, purpose, iconOnly = false) {
  const label = origins.length ? originLabel(origins) : 'No registered workers';
  const counts = new Map();
  for (const key of origins) {
    const name = names.get(key) || key || 'Unknown';
    counts.set(name, (counts.get(name) || 0) + 1);
  }
  const detail = [purpose, label, ...Array.from(counts, ([key,n]) => key + ' ' + n)].join(' · ');
  return html`<span class="ctd-origin" tabindex="0" ...${originHint(detail)} aria-label=${detail}>
    ${originIcon(label)}${iconOnly ? '' : label}</span>`;
}
