import { confirmation } from '../auth/validation.js';
import { layout } from '../auth/forms.js';
import { page, passwordError, submit, dirtyForm } from '../auth/page.js';
export function mount(root, ctx) {
  if (!ctx.account.canChangePassword)
    return layout(root, 'Access denied', 'This account signs in with GitHub.');
  const find = page(root, 'password'),
    editor = find('form');
  find('.identity p').textContent = ctx.account.email;
  function clear() {
    find('#feedback').textContent = '';
    root.querySelectorAll('.field-error').forEach((el) => {
      el.hidden = true;
      el.textContent = '';
    });
    root.querySelectorAll('[aria-invalid]').forEach((el) => el.removeAttribute('aria-invalid'));
    root.querySelectorAll('.visibility[aria-pressed=true]').forEach((button) => button.click());
  }
  dirtyForm(editor, clear, find('#save'), find('#cancel'));
  submit(
    editor,
    root,
    {
      currentPassword: (value) => !value && 'Enter your current password.',
      newPassword: passwordError,
      confirmPassword: confirmation('newPassword'),
    },
    async ({ currentPassword, newPassword }) => {
      await ctx.api('/api/account/change-password', 'POST', { currentPassword, newPassword });
      editor.reset();
      clear();
      find('#feedback').textContent = 'Password changed';
    },
  );
}
