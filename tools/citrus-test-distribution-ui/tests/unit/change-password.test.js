import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/account/change-password.js';
import { context, root, value, submit } from './screen.js';

test('password mismatch sends no request', async () => {
  const ctx=context(); mount(root(),ctx);
  value('currentPassword','old'); value('newPassword','Orange-Lemon123'); value('confirmPassword','different'); await submit();
  expect(ctx.api).not.toHaveBeenCalled();
  value('confirmPassword','Orange-Lemon123'); await submit();
  expect(ctx.api).toHaveBeenCalledWith('/api/account/change-password','POST',{currentPassword:'old',newPassword:'Orange-Lemon123'});
  expect(root().querySelector('[name=newPassword]').value).toBe('');
});

test('only a local account can open the form and an incorrect current password leaves it signed in',async () => {
  const ctx = context();
  ctx.account.canChangePassword = false;
  mount(root(),ctx);
  expect(root().textContent).toContain('Access denied');
  expect(root().querySelector('form')).toBeNull();
  ctx.account.canChangePassword = true;
  mount(root(),ctx);
  ctx.api.mockRejectedValueOnce(new Error('Incorrect password'));
  value('currentPassword','wrong'); value('newPassword','Orange-Lemon123'); value('confirmPassword','Orange-Lemon123'); await submit();
  expect(root().textContent).toContain('Incorrect password');
  expect(ctx.signedOut).not.toHaveBeenCalled();
});
