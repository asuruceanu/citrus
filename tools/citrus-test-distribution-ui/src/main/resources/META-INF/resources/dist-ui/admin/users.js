import { nameRules } from '../auth/validation.js';
import { html } from '../vendor/htm-mini.js';
import {
  page,
  identity,
  passwordError,
  passwordHint,
  notice,
  submit,
  segments,
  runAction,
} from '../auth/page.js';

export async function mount(root, ctx) {
  const users = await ctx.api('/api/users');
  const find = page(root, 'users'),
    query = find('#search'),
    role = find('#role');
  const labels = ['All users', 'Active', 'Inactive'];
  let status = labels[0];
  const roles = ['Member', 'Maintainer', 'Admin'];
  function options(select, filter) {
    select.replaceChildren(
      ...(filter ? [html`<option value="">All roles</option>`] : []),
      ...roles.map((r) => html`<option value=${'ROLE_' + r.toUpperCase()}>${r}</option>`),
    );
  }
  options(role, true);
  const matchesStatus = (u, s) => s === labels[0] || (s === 'Active') === u.activated;
  function render() {
    const needle = query.value.trim().toLowerCase();
    const matches = users.filter(
      (u) =>
        matchesStatus(u, status) &&
        (!role.value || u.authorities.includes(role.value)) &&
        [u.id, u.email, identity(u).name].some((v) => String(v).toLowerCase().includes(needle)),
    );
    find('tbody').replaceChildren(
      ...matches.map((u) => {
        const who = identity(u);
        return html`<tr class="directory-entry">
          <td>
            <div class="who">
              <span class="portrait" aria-hidden="true">${who.initials}</span>
              <div><strong>${who.name}</strong><small>${u.email}</small></div>
            </div>
          </td>
          <td><span class=${'pill role-' + u.authorities[0].slice(5).toLowerCase()}>${who.role}</span></td>
          <td>
            <span class=${'pill status ' + (u.activated ? 'active' : 'inactive')}
              >${u.activated ? 'Active' : 'Inactive'}</span
            >
          </td>
          <td><span class="method">${u.canResetPassword ? 'Password' : 'GitHub'}</span></td>
          <td><button class="act" onClick=${() => edit(u)}>Edit</button></td>
        </tr>`;
      }),
    );
    find('.empty').hidden = matches.length > 0;
    find('.cardfoot').textContent = matches.length + ' of ' + users.length + ' users';
  }
  const reset = segments(
    find('.seg'),
    labels,
    (label) => users.filter((u) => matchesStatus(u, label)).length,
    (label) => {
      status = label;
      render();
    },
  );
  query.oninput = role.onchange = render;
  find('#clear').onclick = () => {
    query.value = '';
    role.value = '';
    reset();
  };
  const dialog = find('dialog'),
    editor = dialog.querySelector('form'),
    footer = editor.querySelector('footer');
  const deleteButton = html`<button type="button" class="act destructive">Delete user</button>`;
  footer.prepend(deleteButton);
  editor.querySelector('button.primary').type = 'submit';
  dialog.querySelectorAll('.close,.cancel').forEach((button) => (button.onclick = () => dialog.close()));
  function edit(user) {
    editor.querySelector('.reset-field')?.remove();
    dialog.querySelector('.screen-feedback')?.remove();
    const self = user.id === ctx.account.id;
    const fields = editor.elements;
    find('#email').textContent = user.email;
    fields.firstName.value = user.firstName || '';
    fields.lastName.value = user.lastName || '';
    options(fields.role, false);
    fields.role.value = user.authorities[0];
    fields.role.disabled = self;
    fields.active.value = user.activated ? 'Active' : 'Inactive';
    fields.active.disabled = self;
    footer.before(
      user.canResetPassword
        ? html`<label class="reset-field"
            >Reset password (optional)
            <input
              name="password"
              type="password"
              autocomplete="new-password"
              aria-describedby="reset-help"
            /><small id="reset-help">${passwordHint}</small></label
          >`
        : html`<p class="reset-field">This user signs in with GitHub.</p>`,
    );
    const path = '/api/users/' + encodeURIComponent(user.id);
    deleteButton.hidden = self;
    runAction(deleteButton, root, async () => {
      if (!window.confirm('Delete ' + user.email + '?')) return;
      await ctx.api(path, 'DELETE');
      await mount(root, ctx);
    });
    submit(
      editor,
      root,
      {
        ...nameRules,
        password: (value) => value && passwordError(value),
        role: (value) => !roles.some((role) => value === 'ROLE_' + role.toUpperCase()) && 'Choose a role.',
        active: (value) => !['Active', 'Inactive'].includes(value) && 'Choose an account status.',
      },
      async (data) => {
        const patch = { firstName: data.firstName, lastName: data.lastName };
        if (!self) Object.assign(patch, { activated: data.active === 'Active', authorities: [data.role] });
        if (data.password) patch.password = data.password;
        await ctx.api(path, 'PUT', patch);
        if (self) await ctx.refreshIdentity();
        await mount(root, ctx);
      },
    );
    dialog.addEventListener(
      'close',
      () => {
        editor.reset();
        editor.querySelector('.reset-field')?.remove();
      },
      { once: true },
    );
    dialog.showModal();
  }
}
