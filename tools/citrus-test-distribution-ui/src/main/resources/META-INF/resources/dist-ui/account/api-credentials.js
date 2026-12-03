import { credentialName } from '../auth/validation.js';
import { html } from '../vendor/htm-mini.js';
import { page, notice, submit, revealCredential, keyIcon, runAction } from '../auth/page.js';

export async function mount(root, ctx) {
  const path = '/api/account/api-credentials',
    entries = await ctx.api(path);
  const find = page(root, 'credentials'),
    query = find('#query'),
    creator = find('#creator'),
    decision = find('#decision');
  function reveal(issued, title) {
    const dialog = find('#reveal');
    find('#reveal-title').textContent = title;
    revealCredential(dialog, issued, find('#new-id'), find('#secret'), find('#copy'), find('#copy-status'));
    dialog.addEventListener('close', () => mount(root, ctx).catch((error) => notice(root, error.message)), {
      once: true,
    });
  }
  find('#create').onclick = () => {
    find('#create-form').reset();
    find('#invalid').hidden = true;
    creator.showModal();
  };
  submit(
    find('#create-form'),
    root,
    {
      name: credentialName('name'),
      expiresAt: (value, form, field) =>
        field.validity.badInput
          ? 'Enter a complete date and time.'
          : value && !(new Date(value).getTime() > Date.now()) && 'Choose an expiry in the future.',
    },
    async (data) => {
      const input = { name: data.name, scopeMode: 'INHERIT_USER' };
      if (data.expiresAt) {
        const expiry = new Date(data.expiresAt);
        input.expiresAt = expiry.toISOString();
      }
      const issued = await ctx.api(path, 'POST', input);
      creator.close();
      reveal(issued, 'API credential created');
    },
  );
  function confirm(row, rotate) {
    const title = rotate ? 'Rotate secret' : 'Revoke credential';
    find('#target-name').textContent = row.name;
    find('#target-id').textContent = row.clientId;
    find('#action-title').textContent = title + '?';
    find('#impact').textContent = rotate
      ? 'Your client ID stays the same. Update your integration with the new secret. Existing tokens work until they expire.'
      : 'This credential and its issued tokens will lose access immediately.';
    const button = find('#confirm');
    button.textContent = title;
    button.className = 'act ' + (rotate ? 'primary' : 'destructive');
    decision.querySelector('.screen-feedback')?.remove();
    runAction(button, root, async () => {
      const url = path + '/' + encodeURIComponent(row.id);
      if (rotate) {
        const issued = await ctx.api(url + '/rotate', 'POST');
        decision.close();
        reveal(issued, 'Secret rotated');
      } else {
        await ctx.api(url, 'DELETE');
        await mount(root, ctx);
      }
    });
    decision.showModal();
  }
  function render() {
    const needle = query.value.trim().toLowerCase();
    const rows = entries.filter((row) =>
      [row.clientId, row.name].some((value) => value.toLowerCase().includes(needle)),
    );
    find('#rows').replaceChildren(
      ...rows.map((row) => {
        const expired = row.expiresAt && Date.parse(row.expiresAt) <= Date.now();
        return html`<article class="entry">
          <div class="name-cell">
            <span class="portrait" aria-hidden="true">${keyIcon()}</span>
            <div><strong>${row.name}</strong><code>${row.clientId}</code></div>
          </div>
          <div class="access">
            ${row.scopeMode === 'INHERIT_USER' ? 'Account permissions' : (row.permissions || []).join(', ')}
          </div>
          <div class="expiry">${row.expiresAt ? new Date(row.expiresAt).toLocaleString() : 'No expiry'}</div>
          <div class="row-actions">
            ${
              row.active === false
                ? html`<span class="pill status">Revoked</span>`
                : [
                    expired
                      ? html`<span class="pill status">Expired</span>`
                      : html`<button class="act" onClick=${() => confirm(row, true)}>Rotate secret</button>`,
                    html`<button class="act" onClick=${() => confirm(row, false)}>Revoke</button>`,
                  ]
            }
          </div>
        </article>`;
      }),
    );
    find('.empty').hidden = rows.length > 0;
    find('.empty-message').textContent = entries.length
      ? 'No matching credentials'
      : 'No API credentials yet';
    find('#reset').hidden = !needle;
    find('.cardfoot').textContent = rows.length + ' of ' + entries.length + ' credentials';
  }
  query.oninput = render;
  find('#reset').onclick = () => {
    query.value = '';
    render();
  };
  render();
}
