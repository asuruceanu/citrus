import { context, root, submit, value } from './screen.js';
import * as setup from '../../src/main/resources/META-INF/resources/dist-ui/auth/setup.js';
import * as register from '../../src/main/resources/META-INF/resources/dist-ui/auth/register.js';
import * as login from '../../src/main/resources/META-INF/resources/dist-ui/auth/login.js';
import * as profile from '../../src/main/resources/META-INF/resources/dist-ui/account/profile.js';
import * as credentials from '../../src/main/resources/META-INF/resources/dist-ui/account/api-credentials.js';
import * as pools from '../../src/main/resources/META-INF/resources/dist-ui/admin/provisioner-credentials.js';
import * as providers from '../../src/main/resources/META-INF/resources/dist-ui/admin/providers.js';
import * as users from '../../src/main/resources/META-INF/resources/dist-ui/admin/users.js';

const input = (name) => root().querySelector('[name="' + name + '"]');
function expectError(name, pattern) {
  const el = input(name);
  expect(el.getAttribute('aria-invalid')).toBe('true');
  const descriptions = el
    .getAttribute('aria-describedby')
    .split(/\s+/)
    .map((id) => document.getElementById(id));
  expect(descriptions.some((node) => node && !node.hidden && pattern.test(node.textContent))).toBe(true);
}
function correct(name, text) {
  value(name, text);
  input(name).dispatchEvent(new Event('input', { bubbles: true }));
}
test.each([setup, register])(
  'registration identifies all invalid fields and clears errors as corrected',
  async (screen) => {
    const ctx = context();
    screen.mount(root(), ctx);
    value('email', 'bad..email@example.org');
    value('firstName', 'a'.repeat(51));
    value('password', 'weak');
    await submit();
    expectError('email', /email/i);
    expectError('firstName', /50/);
    expectError('password', /15/);
    expectError('confirmPassword', /confirm/i);
    expect(document.activeElement).toBe(input('email'));
    expect(ctx.api).not.toHaveBeenCalled();
    correct('firstName', '');
    expect(input('firstName').hasAttribute('aria-invalid')).toBe(false);
    correct('password', 'Orange-Lemon123');
    correct('confirmPassword', 'Orange-Lemon123');
    correct('password', 'Another-Strong123');
    expectError('confirmPassword', /match/i);
  },
);
test('login identifies both missing fields', async () => {
  const ctx = context();
  login.mount(root(), ctx);
  await submit();
  expectError('username', /email/i);
  expectError('password', /password/i);
  expect(ctx.api).not.toHaveBeenCalled();
});
test('profile validates on blur and cancel clears the field error', async () => {
  const ctx = context();
  profile.mount(root(), ctx);
  correct('lastName', 'x'.repeat(51));
  input('lastName').dispatchEvent(new Event('focusout', { bubbles: true }));
  expectError('lastName', /50/);
  root().querySelector('#cancel').click();
  expect(input('lastName').hasAttribute('aria-invalid')).toBe(false);
});
test('personal credential validates name and optional expiry together', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue([]);
  await credentials.mount(root(), ctx);
  root().querySelector('#create').click();
  value('name', '   ');
  value('expiresAt', '2000-01-01T12:00');
  await submit();
  expectError('name', /name/i);
  expectError('expiresAt', /future/i);
  expect(ctx.api).toHaveBeenCalledTimes(1);
});
test('pool credential requires a label and pool access and catches a long reservation', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue([]);
  await pools.mount(root(), ctx);
  root().querySelector('#issue').click();
  await submit();
  expectError('name', /label/i);
  expectError('poolNames', /pool/i);
  correct('poolNames', 'x'.repeat(256));
  expectError('poolNames', /255/);
  expect(ctx.api).toHaveBeenCalledTimes(3);
});
test('requires a pool for an autoscaler key', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue([]);
  await pools.mount(root(), ctx);
  root().querySelector('#issue').click();
  root().querySelector('[name=kind][value=autoscaler]').click();
  value('name', 'Scaler');
  await submit();
  expectError('poolIds', /^Choose at least one pool\.$/);
  expect(ctx.api).toHaveBeenCalledTimes(3);
  root().querySelector('[name=kind][value=provisioner]').click();
  expect(input('poolIds').hasAttribute('aria-invalid')).toBe(false);
});
test('enabling GitHub identifies missing credentials and a malformed allowlist at the fields', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue({ enabled: false, allowedOrganizations: [] });
  await providers.mount(root(), ctx);
  root().querySelector('#configure').click();
  input('enabled').click();
  value('organizations', 'citrus, ,team');
  await submit();
  expectError('clientId', /client ID/i);
  expectError('clientSecret', /secret/i);
  expectError('organizations', /organization/i);
  expect(ctx.api).toHaveBeenCalledTimes(1);
});
test('admin editing a user validates names and the optional reset password together', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue([{ ...ctx.account, id: 'other', activated: true, canResetPassword: true }]);
  await users.mount(root(), ctx);
  root().querySelector('tbody button').click();
  value('firstName', 'x'.repeat(51));
  value('password', 'test');
  await submit();
  expectError('firstName', /50/);
  expectError('password', /15/);
  expect(ctx.api).toHaveBeenCalledTimes(1);
});

test('a server-side email conflict stays on email while other fields are edited', async () => {
  const ctx = context();
  register.mount(root(), ctx);
  ctx.api.mockRejectedValueOnce(
    Object.assign(new Error('Email already in use'), { status: 409, field: 'email' }),
  );
  value('email', 'member@example.org');
  value('password', 'Orange-Lemon123');
  value('confirmPassword', 'Orange-Lemon123');
  await submit();
  expectError('email', /already/i);
  correct('firstName', 'New');
  expectError('email', /already/i);
  correct('email', 'new@example.org');
  expect(input('email').hasAttribute('aria-invalid')).toBe(false);
});
