import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/setup.js';
import { context, root, value, submit } from './screen.js';

test('welcome submits first admin and exposes the credential on success', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue({clientId:'admin',clientSecret:'issued'});
  mount(root(),ctx);
  value('email','first@example.org'); value('password','Orange-Lemon123'); value('confirmPassword','Orange-Lemon123');
  await submit();
  expect(ctx.api.mock.calls[0][0]).toBe('/api/setup/admin');
  expect(root().textContent).toContain('issued');
});

test('setup recovers when another operator registers first', async () => {
  const ctx = context();
  ctx.api.mockRejectedValueOnce(Object.assign(new Error('Setup complete'),{status:409}));
  mount(root(),ctx);
  value('email','first@example.org'); value('password','Orange-Lemon123'); value('confirmPassword','Orange-Lemon123');
  await submit();
  expect(ctx.navigate).toHaveBeenCalledWith('login');
  expect(root().querySelector('#success').hidden).toBe(true);
  expect(root().querySelector('#secret').textContent.trim()).toBe('');
});
