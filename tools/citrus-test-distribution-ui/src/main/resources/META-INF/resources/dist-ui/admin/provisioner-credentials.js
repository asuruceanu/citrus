import { credentialName } from '../auth/validation.js';
import { html } from '../vendor/htm-mini.js';
import { page, notice, segments, submit, revealCredential, keyIcon, runAction } from '../auth/page.js';

// Text that applies to one type of credential only is marked with data-kind in the template.
function showKind(container, kind) {
  container.querySelectorAll('[data-kind]').forEach((element) => {
    element.hidden = element.dataset.kind !== kind;
  });
}

export async function mount(root, ctx) {
  const path = '/api/admin/provisioner-credentials';
  const keyPath = '/api/admin/autoscaler-keys';
  const [pools, provisioners, keys] = await Promise.all([
    ctx.api('/api/v1/agent-pools'),
    ctx.api(path),
    ctx.api(keyPath),
  ]);
  const entries = [
    ...provisioners.map((row) => ({
      ...row,
      kind: 'provisioner',
      type: 'Provisioner',
      ref: row.clientId,
      revokePath: path + '/' + encodeURIComponent(row.clientId),
    })),
    ...keys.map((row) => ({
      ...row,
      kind: 'autoscaler',
      type: 'Autoscaler key',
      ref: row.keyPrefix,
      poolNames: [],
      revokePath: keyPath + '/' + encodeURIComponent(row.id),
    })),
  ].sort((first, second) => new Date(first.issuedAt) - new Date(second.issuedAt));
  const find = page(root, 'provisioners'),
    query = find('#query'),
    creator = find('#creator'),
    editor = find('#issueform');
  const labels = ['All credentials', 'Active', 'Revoked'];
  const names = new Map(pools.map((pool) => [pool.poolId, pool.displayName]));
  let status = labels[0];
  function render() {
    const needle = query.value.trim().toLowerCase();
    const visible = entries.filter(
      (row) => (status === labels[0] || status === row.status) && row.ref.toLowerCase().includes(needle),
    );
    find('#rows').replaceChildren(
      ...visible.map(
        (row) =>
          html`<article class="columns record">
            <div class="ident">
              <span class="portrait" aria-hidden="true">${keyIcon()}</span>
              <div><strong>${row.name}</strong><code>${row.ref}</code><small class="kind">${row.type}</small></div>
            </div>
            <div class="grants">
              ${row.poolIds.map((id) => html`<span class="grant">${names.get(id) || id}</span>`)}
              ${row.poolNames.map((name) => html`<span class="grant reserved">Reserved · ${name}</span>`)}
            </div>
            <div class="issuer">
              ${row.issuer}<small>${row.issuedAt ? new Date(row.issuedAt).toLocaleDateString() : ''}</small>
            </div>
            <span class=${'pill status ' + (row.status === 'Active' ? 'active' : '')}>${row.status}</span>
            ${row.status === 'Active' ? html`<button class="act" onClick=${() => confirm(row)}>Revoke</button>` : null}
          </article>`,
      ),
    );
    find('.empty').hidden = visible.length > 0;
    find('.empty-message').textContent = entries.length
      ? 'No matching credentials'
      : 'No pool credentials yet';
    find('#reset').hidden = !(needle || status !== labels[0]);
    find('.cardfoot').textContent = visible.length + ' of ' + entries.length + ' credentials';
  }
  const reset = segments(
    find('.seg'),
    labels,
    (label) => entries.filter((row) => label === labels[0] || row.status === label).length,
    (label) => {
      status = label;
      render();
    },
  );
  query.oninput = render;
  find('#reset').onclick = () => {
    query.value = '';
    reset();
  };
  // Autoscaler keys work with independently managed pools only.
  const onDemand = new Set(pools.filter((pool) => pool.provisioningRevision != null).map((pool) => pool.poolId));
  find('#choices').replaceChildren(
    ...(pools.length
      ? pools.map(
          (pool) =>
            html`<label class="choice"
              ><input type="checkbox" name="poolId" value=${pool.poolId} /> ${pool.displayName}</label
            >`,
        )
      : [html`<span data-kind="provisioner">No existing pools. Reserve a name below.</span>`]),
    ...(onDemand.size === pools.length
      ? [html`<span data-kind="autoscaler">No independently managed pools yet.</span>`]
      : []),
  );
  const kind = () => editor.querySelector('[name=kind]:checked').value;
  // Disabled controls are neither sent nor validated, so choices made for the other type stay behind.
  function applyKind() {
    const forKey = kind() === 'autoscaler';
    showKind(creator, kind());
    editor.querySelectorAll('[name=poolId]').forEach((input) => {
      input.disabled = forKey && onDemand.has(input.value);
      input.closest('label').hidden = input.disabled;
    });
    editor.querySelector('[name=poolNames]').disabled = forKey;
    editor.querySelector('[name=name]').placeholder = forKey
      ? 'e.g. Release autoscaler'
      : 'e.g. Release provisioner';
  }
  // The server refuses `poolIds` as a whole, but the boxes to change have other names.
  const poolsChanged = () =>
    editor.querySelector('[name=poolIds]').dispatchEvent(new Event('input', { bubbles: true }));
  find('#choices').onchange = poolsChanged;
  editor.querySelectorAll('[name=kind]').forEach(
    (input) =>
      (input.onchange = () => {
        applyKind();
        poolsChanged();
      }),
  );
  find('#issue').onclick = () => {
    editor.reset();
    applyKind();
    find('#validation').hidden = true;
    creator.showModal();
  };
  submit(
    editor,
    root,
    {
      name: credentialName('label'),
      poolIds: () =>
        kind() === 'autoscaler' &&
        !editor.querySelector('[name=poolId]:checked:enabled') &&
        'Choose at least one pool.',
      poolNames: (value) => {
        if (!value.trim())
          return (
            !editor.querySelector('[name=poolId]:checked') && 'Choose a pool or enter a name to reserve.'
          );
        const requested = value.split(',').map((name) => name.trim());
        if (requested.some((name) => !name)) return 'Enter a pool name between each comma.';
        if (requested.some((name) => name.length > 255))
          return 'Use 255 characters or fewer for each pool name.';
        if (requested.some((name) => pools.some((pool) => pool.displayName === name)))
          return 'Select the existing pool above instead of reserving its name.';
      },
    },
    async (data) => {
      const issuedKind = kind();
      const forKey = issuedKind === 'autoscaler';
      const name = data.name.trim();
      const poolIds = new FormData(editor).getAll('poolId');
      let issued;
      if (forKey) {
        const { keyPrefix, key } = await ctx.api(keyPath, 'POST', { name, poolIds });
        issued = { clientId: keyPrefix, clientSecret: key };
      } else {
        const poolNames = data.poolNames
          .split(',')
          .map((poolName) => poolName.trim())
          .filter(Boolean);
        try {
          issued = await ctx.api(path, 'POST', { name, poolIds, poolNames });
        } catch (error) {
          if (error.status === 409) error.field = 'poolNames';
          throw error;
        }
      }
      creator.close();
      const dialog = find('#reveal');
      showKind(dialog, issuedKind);
      revealCredential(
        dialog,
        issued,
        find('#newId'),
        find('#newSecret'),
        find('#copy'),
        find('#copyStatus'),
        forKey ? 'Key copied' : undefined,
      );
      dialog.addEventListener('close', () => mount(root, ctx).catch((error) => notice(root, error.message)), {
        once: true,
      });
    },
  );
  function confirm(row) {
    const dialog = find('#confirm');
    find('#target').replaceChildren(
      html`<strong>${row.name}</strong>`,
      html`<code>${row.ref}</code>`,
      html`<small>${[...row.poolIds.map((id) => names.get(id) || id), ...row.poolNames].join(', ')}</small>`,
    );
    showKind(dialog, row.kind);
    dialog.querySelector('.screen-feedback')?.remove();
    runAction(find('#revoke'), root, async () => {
      await ctx.api(row.revokePath, 'DELETE');
      await mount(root, ctx);
    });
    dialog.showModal();
  }
}
