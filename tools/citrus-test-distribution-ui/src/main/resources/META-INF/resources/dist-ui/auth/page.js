import { validateFields } from './validation.js';
import * as views from './views.js';
import { html } from '../vendor/htm-mini.js';

export const passwordHint =
  'Use at least 15 characters. Include uppercase and lowercase letters, a number, and a symbol such as ! or #.';

export function passwordError(value) {
  if (Array.from(value).length < 15) return 'Use at least 15 characters for your password.';
  const missing = [
    [/\p{Lu}/u, 'an uppercase letter'],
    [/\p{Ll}/u, 'a lowercase letter'],
    [/\p{Nd}/u, 'a number'],
    [/[\p{P}\p{S}]/u, 'a symbol such as ! or #'],
  ]
    .filter(([pattern]) => !pattern.test(value))
    .map(([, label]) => label);
  if (missing.length)
    return (
      'Add ' +
      new Intl.ListFormat('en', { style: 'long', type: 'conjunction' }).format(missing) +
      ' to your password.'
    );
  if (new Blob([value]).size > 72)
    return 'Choose a shorter password. Some characters take up more space than others.';
  return '';
}

export function page(root, name) {
  root.classList.add('ctd-screen');
  root.classList.toggle('login-stage', ['login', 'setup', 'register', 'recovery', 'resume'].includes(name));
  root.dataset.view = name;
  // These templates contain only static application markup. Bind all account and server values as text.
  root.innerHTML = views[name];
  const find = (selector) => root.querySelector(selector);
  const slot = find('ctd-navigation');
  if (slot) root.settingsNav ? slot.replaceWith(root.settingsNav) : slot.remove();
  if (find('#length-hint')) find('#length-hint').textContent = passwordHint;
  root.querySelectorAll('button.visibility').forEach((button) => {
    const input = find('#' + button.getAttribute('aria-controls'));
    function update() {
      const visible = input.type === 'text';
      button.setAttribute(
        'aria-label',
        (visible ? 'Hide ' : 'Show ') + (input.labels?.[0]?.textContent.trim().toLowerCase() || 'password'),
      );
      button.setAttribute('aria-pressed', String(visible));
      button.replaceChildren(
        html`<svg class="ico" viewBox="0 0 24 24" aria-hidden="true">
          <path d="M2 12s3.5-7 10-7 10 7 10 7-3.5 7-10 7S2 12 2 12z" />
          <circle cx="12" cy="12" r="3" />
          ${visible ? html`<path d="M3 3l18 18" />` : null}
        </svg>`,
      );
    }
    button.onclick = () => {
      input.type = input.type === 'password' ? 'text' : 'password';
      update();
    };
    update();
  });
  root.querySelectorAll('[data-dismiss],[data-close]').forEach((button) => {
    button.onclick = () => button.closest('dialog').close();
  });
  return find;
}

export function notice(root, text) {
  const host = root.querySelector('dialog[open]') || root;
  let target = [...host.querySelectorAll('[role=alert], #feedback, .feedback')].find(
    (el) => !el.hasAttribute('data-field-error') && !el.closest('dialog:not([open]),form[hidden]'),
  );
  if (!target) {
    target = document.createElement('p');
    target.className = 'screen-feedback';
    target.setAttribute('role', 'alert');
    (host.querySelector('form:not([hidden]), .wrap, .login-fields') || host).append(target);
  }
  target.textContent = text;
  target.hidden = !text;
}

export function submit(form, root, rules, action) {
  const fields = validateFields(form, rules);
  form.onsubmit = async (event) => {
    event.preventDefault();
    if (form.dataset.busy || !fields.valid()) return;
    form.dataset.busy = 'true';
    const button = form.querySelector('[type=submit],button.primary');
    if (button) button.disabled = true;
    try {
      await action(Object.fromEntries(new FormData(form)));
    } catch (error) {
      if (!fields.reject(error.field, error.message)) notice(root, error.message);
    } finally {
      delete form.dataset.busy;
      if (button) button.disabled = false;
      form.dispatchEvent(new Event('settled'));
    }
  };
}

export function copy(button, value, status, success = 'Secret copied') {
  button.onclick = async () => {
    try {
      await navigator.clipboard.writeText(value());
      status.textContent = success;
    } catch {
      status.textContent = 'Select the displayed text and copy it manually.';
    }
  };
}

export function identity(account) {
  const names = [account.firstName, account.lastName].filter(Boolean);
  return {
    name: names.join(' ') || account.email,
    initials: (names.length ? names : [account.email])
      .map((n) => Array.from(n)[0])
      .join('')
      .toUpperCase(),
    role: account.authorities?.includes('ROLE_ADMIN')
      ? 'Administrator'
      : account.authorities?.includes('ROLE_MAINTAINER')
        ? 'Maintainer'
        : 'Member',
  };
}

export function githubChoice(find, enabled) {
  const group = find('#github-method');
  if (!enabled) {
    group?.remove();
    return;
  }
  const old = find('#github'),
    link = document.createElement('a');
  link.className = old.className;
  link.append(...old.childNodes);
  old.replaceWith(link);
  group.hidden = false;
  const remember = find('#remember');
  const update = () => {
    link.href = '/oauth2/authorization/github?rememberMe=' + remember.checked;
  };
  remember.onchange = update;
  update();
}

export function dirtyForm(form, reset, save, cancel) {
  const changed = () =>
    Array.from(form.elements).some((el) => el.tagName === 'INPUT' && el.value !== el.defaultValue);
  const update = () => {
    save.disabled = !changed();
    cancel.hidden = !changed();
  };
  form.addEventListener('input', update);
  form.addEventListener('settled', update);
  cancel.onclick = () => {
    form.reset();
    reset();
    update();
  };
  update();
}

export function keyIcon() {
  return html`<svg class="ico" viewBox="0 0 24 24" aria-hidden="true">
    <path d="M14 10a4 4 0 1 1 8 0 4 4 0 0 1-8 0 M14 12L4 21H2v-4l9-8" />
  </svg>`;
}

export function segments(container, labels, count, change) {
  const buttons = labels.map(
    (label) => html`<button type="button">${label} <em>${count(label)}</em></button>`,
  );
  function select(label) {
    buttons.forEach((button, i) => button.setAttribute('aria-pressed', String(labels[i] === label)));
    change(label);
  }
  buttons.forEach((button, i) => (button.onclick = () => select(labels[i])));
  container.replaceChildren(...buttons);
  select(labels[0]);
  return () => select(labels[0]);
}

// A revealed secret lives only in the open dialog. Escape and Done both clear it.
export function revealCredential(dialog, issued, id, secret, button, status, copied) {
  id.textContent = issued.clientId;
  secret.textContent = issued.clientSecret;
  status.textContent = '';
  copy(button, () => secret.textContent, status, copied);
  dialog.addEventListener(
    'close',
    () => {
      id.textContent = '';
      secret.textContent = '';
      button.onclick = null;
    },
    { once: true },
  );
  dialog.showModal();
}

export function runAction(button, root, action) {
  button.onclick = async () => {
    button.disabled = true;
    try {
      await action();
    } catch (error) {
      notice(root, error.message);
    } finally {
      button.disabled = false;
    }
  };
}
