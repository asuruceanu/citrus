// The coordinator accepts international email addresses and limits each domain label to 63 characters.
const atom = "[\\p{L}\\p{N}!#$%&'*+/=?^_`{|}~-]+";
const domain = '[\\p{L}\\p{N}](?:[\\p{L}\\p{N}-]{0,61}[\\p{L}\\p{N}])?';
const emailPattern = new RegExp(
  '^' + atom + '(?:\\.' + atom + ')*@' + domain + '(?:\\.' + domain + ')*$',
  'u',
);

export function emailError(value) {
  if (!value) return 'Enter your email address.';
  if (value.length < 5 || value.length > 254 || !emailPattern.test(value))
    return 'Enter a valid email address, such as name@example.org.';
}

export const nameRules = {
  firstName: (value) => value.length > 50 && 'Use 50 characters or fewer for your first name.',
  lastName: (value) => value.length > 50 && 'Use 50 characters or fewer for your last name.',
};

export function credentialName(label) {
  return (value) =>
    !value.trim()
      ? 'Enter a credential ' + label + '.'
      : value.trim().length > 255 && 'Use 255 characters or fewer for the credential ' + label + '.';
}

export function confirmation(other) {
  return (value, form) =>
    !value
      ? 'Confirm your new password.'
      : value !== form.elements.namedItem(other).value && 'Passwords do not match';
}

export function organizationError(value) {
  if (!value.trim()) return '';
  if (value.split(',').some((part) => !part.trim() || /[\s/@]/u.test(part.trim()))) {
    return 'Enter organization names separated by commas, such as citrus-team, release-team.';
  }
}

const bindings = new WeakMap();

export function validateFields(form, rules, touched = new Set()) {
  bindings.get(form)?.abort();
  const controller = new AbortController();
  bindings.set(form, controller);
  const options = { signal: controller.signal };
  form.noValidate = true;
  const rejected = new Map();
  const errors = new Map();

  function display(field, message) {
    let target = errors.get(field);
    if (!target && !message) return;
    if (!target) {
      const id = (field.id || form.id + '-' + field.name) + '-error';
      target = form.querySelector('[id="' + id + '"]');
      if (!target) {
        target = document.createElement('small');
        target.id = id;
        const wrapper = field.closest('.control,.password-control,.read-field') || field;
        wrapper.after(target);
      }
      const descriptions = new Set(
        (field.getAttribute('aria-describedby') || '').split(/\s+/).filter(Boolean),
      );
      descriptions.add(id);
      field.setAttribute('aria-describedby', [...descriptions].join(' '));
      target.dataset.fieldError = '';
      errors.set(field, target);
    }
    if (message) {
      field.setAttribute('aria-invalid', 'true');
      target.setAttribute('role', 'alert');
    } else {
      field.removeAttribute('aria-invalid');
      target.removeAttribute('role');
    }
    target.hidden = !message;
    if (target.textContent !== (message || '')) target.textContent = message || '';
  }

  function check(field) {
    const message =
      !field.disabled &&
      !field.readOnly &&
      (rules[field.name](field.value, form, field) || rejected.get(field.name));
    display(field, message);
    return !message;
  }
  form.addEventListener(
    'focusout',
    (event) => {
      const field = event.target;
      if (event.relatedTarget?.type === 'submit') return;
      if (Object.hasOwn(rules, field.name)) {
        touched.add(field.name);
        check(field);
      }
    },
    options,
  );
  function changed(event) {
    rejected.delete(event.target.name);
    if (event.type === 'change' && event.target.matches('select, [type=checkbox]') && Object.hasOwn(rules,event.target.name)) {
      touched.add(event.target.name);
    }
    refresh();
  }
  function refresh() {
    for (const field of form.elements) {
      if (touched.has(field.name) && Object.hasOwn(rules, field.name)) check(field);
    }
  }
  refresh();
  form.addEventListener('input', changed, options);
  form.addEventListener('change', changed, options);
  form.addEventListener(
    'reset',
    () => {
      touched.clear();
      rejected.clear();
      for (const field of errors.keys()) display(field, '');
    },
    options,
  );
  return {
    valid() {
      rejected.clear();
      let first;
      for (const field of form.elements) {
        if (!Object.hasOwn(rules, field.name)) continue;
        touched.add(field.name);
        if (!check(field) && !first) first = field;
      }
      first?.focus();
      return !first;
    },
    reject(name, message) {
      const field = Array.from(form.elements).find(
        (el) => el.name && (el.name === name || el.dataset.apiField === name),
      );
      if (!field || !Object.hasOwn(rules, field.name)) return false;
      touched.add(field.name);
      rejected.set(field.name, message);
      display(field, message);
      field.focus();
      return true;
    },
  };
}
