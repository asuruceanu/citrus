import { nameRules } from '../auth/validation.js';
import { page, identity, submit, dirtyForm } from '../auth/page.js';
export function mount(root, ctx) {
  const find = page(root, 'profile');
  function show(account) {
    const who = identity(account);
    find('.monogram').textContent = who.initials;
    find('#display-name').textContent = who.name;
    find('.pill').textContent = who.role;
    find('.pill').className = 'pill role-' + account.authorities[0].slice(5).toLowerCase();
    find('[name=email]').defaultValue = account.email;
    for (const name of ['firstName', 'lastName']) {
      const input = find('[name=' + name + ']');
      input.defaultValue = input.value = account[name] || '';
    }
  }
  show(ctx.account);
  const editor = find('form');
  dirtyForm(
    editor,
    () => {
      find('#feedback').textContent = '';
    },
    find('#save'),
    find('#cancel'),
  );
  submit(editor, root, nameRules, async ({ firstName, lastName }) => {
    await ctx.api('/api/account', 'POST', { firstName, lastName });
    show((await ctx.refreshIdentity()) || { ...ctx.account, firstName, lastName });
    find('#feedback').textContent = 'Profile saved';
  });
}
