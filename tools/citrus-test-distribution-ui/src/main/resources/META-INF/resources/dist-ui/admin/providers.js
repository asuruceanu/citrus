import { organizationError } from '../auth/validation.js';
import { page, notice, submit, copy } from '../auth/page.js';

export async function mount(root, ctx) {
  const path = '/api/admin/authentication-providers/github';
  const config = await ctx.api(path);
  const find = page(root, 'providers'),
    registration = find('#signup'),
    editor = find('#editor');
  registration.checked = ctx.info.registration.enabled;
  registration.onchange = async () => {
    registration.disabled = true;
    try {
      await ctx.api('/api/admin/registration', 'PUT', { enabled: registration.checked });
      ctx.info.registration.enabled = registration.checked;
    } catch (error) {
      registration.checked = ctx.info.registration.enabled;
      notice(root, error.message);
    } finally {
      registration.disabled = false;
    }
  };
  const available = config.enabled && config.available !== false;
  find('#state').textContent = available ? 'Enabled' : config.enabled ? 'Unavailable' : 'Disabled';
  find('#state').classList.toggle('active', available);
  find('#summary').textContent =
    config.status ||
    (config.secretConfigured ? 'Client credentials are saved.' : 'No client secret is saved.');
  find('#secretHint').textContent = config.secretConfigured
    ? 'Leave empty to keep the saved secret.'
    : 'Enter the secret from your GitHub OAuth app.';
  find('#url').textContent = config.callbackUrl || 'Configure the coordinator public origin';
  find('#copy').disabled = !config.callbackUrl;
  copy(find('#copy'), () => config.callbackUrl, find('.feedback'), 'Callback URL copied');
  find('#clearRow').hidden = !config.secretConfigured;
  function reset() {
    find('#enabled').checked = config.enabled;
    find('#enabled').disabled = false;
    find('#clear').checked = false;
    find('#clientId').value = config.clientId || '';
    find('#secret').value = '';
    find('#secret').disabled = false;
    find('#orgs').value = config.allowedOrganizations.join(', ');
    find('#warning').hidden = true;
  }
  function expand(open) {
    editor.reset();
    reset();
    editor.hidden = !open;
    find('#configure').setAttribute('aria-expanded', String(open));
    if (open) find('#enabled').focus();
    else find('#configure').focus();
  }
  reset();
  find('#configure').onclick = () => expand(editor.hidden);
  find('#cancel').onclick = () => expand(false);
  editor.onchange = () => {
    const clear = find('#clear').checked;
    if (clear) {
      find('#enabled').checked = false;
      find('#secret').value = '';
    }
    find('#enabled').disabled = clear;
    find('#secret').disabled = clear;
    find('#warning').hidden = !config.enabled || find('#enabled').checked;
  };
  const confirm = find('dialog');
  find('#back').onclick = () => confirm.close();
  async function save(patch) {
    if (Object.keys(patch).length) await ctx.api(path, 'PATCH', patch);
    await mount(root, ctx);
    notice(root, 'Provider settings saved');
  }
  submit(
    editor,
    root,
    {
      enabled: () => find('#enabled').checked && config.callbackUrl === null && 'Configure the coordinator public origin before enabling GitHub.',
      clientId: (value) =>
        value.trim().length > 255
          ? 'Use 255 characters or fewer for the client ID.'
          : find('#enabled').checked && !value.trim() && 'Enter the GitHub OAuth app client ID.',
      clientSecret: (value) =>
        value && !value.trim()
          ? 'Enter a client secret or leave the field empty.'
          : new Blob([value]).size > 3038
            ? 'This secret is too long. Paste the client secret from your GitHub OAuth app.'
            : find('#enabled').checked &&
              !config.secretConfigured &&
              !value &&
              'Enter the GitHub OAuth app client secret.',
      organizations: organizationError,
    },
    async (data) => {
      const patch = {};
      if (!!data.enabled !== config.enabled) patch.enabled = !!data.enabled;
      if (data.clientId !== (config.clientId || '')) patch.clientId = data.clientId;
      if (data.clientSecret) patch.clientSecret = data.clientSecret;
      const organizations = data.organizations
        .split(',')
        .map((value) => value.trim())
        .filter(Boolean);
      if (JSON.stringify(organizations) !== JSON.stringify(config.allowedOrganizations))
        patch.allowedOrganizations = organizations;
      if (!data.clearSecret) return save(patch);
      find('#confirm').onclick = async (event) => {
        const button = event.currentTarget;
        button.disabled = true;
        try {
          await save({ ...patch, enabled: false, clearSecret: true });
        } catch (error) {
          confirm.close();
          notice(root, error.message);
        } finally {
          button.disabled = false;
        }
      };
      confirm.showModal();
    },
  );
}
