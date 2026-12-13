import { html } from '../vendor/htm-mini.js';

export function layout(root, title, content) {
  root.replaceChildren(html`<section class="account-panel"><header class="account-heading"><h1>${title}</h1></header><div class="account-body">${content}
    <p role="alert" class="account-message"></p></div></section>`);
}

export function message(root, text) {
  const target = root.querySelector('[role=alert]');
  if (target) target.textContent = text;
}
