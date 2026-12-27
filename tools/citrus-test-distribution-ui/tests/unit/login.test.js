import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/login.js';
import { context, root, value, submit } from './screen.js';

test('login reflects provider availability and defaults to a remembered session', async () => {
  const ctx=context();
  mount(root(),ctx);
  expect(root().querySelector('[name=rememberMe]').checked).toBe(true);
  expect(root().querySelector('a[href="#register"]')).not.toBeNull();
  expect(root().querySelector('a[href*="rememberMe=true"]')).not.toBeNull();
  root().querySelector('[name=rememberMe]').click();
  expect(root().querySelector('a[href*="rememberMe=false"]')).not.toBeNull();
  ctx.info.registration.enabled=false; ctx.info.github.enabled=false;
  ctx.githubFailure=true; mount(root(),ctx);
  expect(root().textContent).toContain('GitHub sign-in wasn’t completed');
  expect(root().querySelector('a[href="#register"]')).toBeNull();
  expect(root().querySelector('a[href="#recovery"]')).not.toBeNull();
});

test('password login submits the current checkbox choice and retains the form on failure',async () => {
  const ctx = context();
  ctx.api.mockRejectedValueOnce(new Error('Invalid credentials'));
  mount(root(),ctx);
  value('username','local@example.org'); value('password','password');
  root().querySelector('[name=rememberMe]').click();
  await submit();
  const [path,method,form] = ctx.api.mock.calls[0];
  expect([path,method]).toEqual(['/api/authenticate','POST']);
  expect(Object.fromEntries(form)).toEqual({username:'local@example.org',password:'password',rememberMe:'false'});
  expect(root().textContent).toContain('Invalid credentials');
  expect(ctx.signedIn).not.toHaveBeenCalled();
});
