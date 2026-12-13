import { html } from './vendor/htm-mini.js';

export function citrusLogoSvg() {
  return html`
    <svg class="brand-logo" viewBox="0 0 64 64" aria-hidden="true">
      <circle cx="32" cy="32" r="30" fill="#f5921d" />
      <circle cx="32" cy="32" r="24" fill="#fff7ed" />
      <g fill="#f7ad19">
        <path d="M32 10 A22 22 0 0 1 46 16 L33 30 Z" />
        <path d="M48 18 A22 22 0 0 1 54 31 L34 31 Z" fill="#f5921d" />
        <path d="M54 33 A22 22 0 0 1 48 46 L34 33 Z" />
        <path d="M46 48 A22 22 0 0 1 33 54 L33 34 Z" fill="#f15a24" />
        <path d="M31 54 A22 22 0 0 1 18 48 L31 34 Z" />
        <path d="M16 46 A22 22 0 0 1 10 33 L30 33 Z" fill="#f5921d" />
        <path d="M10 31 A22 22 0 0 1 16 18 L30 31 Z" />
        <path d="M18 16 A22 22 0 0 1 31 10 L31 30 Z" fill="#f15a24" />
      </g>
    </svg>
  `;
}

export function brandWords() {
  return html`<span class="brand-words"><span class="brand-name">Citrus</span>
    <span class="product-name"><svg class="distribution-mark" aria-hidden="true" viewBox="0 0 26 22" fill="none">
      <path stroke="#f8a73f" stroke-width="1.55" stroke-linecap="round"
        d="M4 11h5c5 0 5-7 10-7h2 M9 11h12 M9 11c5 0 5 7 10 7h2"/>
      <g fill="#ffd28a"><rect x="1" y="9" width="4" height="4" rx="1"/>
        <rect class="terminal" x="20" y="2" width="4" height="4" rx="1"/>
        <rect class="terminal" x="20" y="9" width="4" height="4" rx="1"/>
        <rect class="terminal" x="20" y="16" width="4" height="4" rx="1"/>
      </g></svg><span>Test Distribution</span></span></span>`;
}
