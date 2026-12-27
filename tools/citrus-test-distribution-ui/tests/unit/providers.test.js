import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/admin/providers.js';
import { context, root } from './screen.js';
test('administrator can save local sign-up independently of GitHub',async () => {
  const ctx=context(); ctx.api.mockResolvedValueOnce({enabled:false,secretConfigured:true,allowedOrganizations:[]});
  await mount(root(),ctx);
  const box=root().querySelector('[name=registration]'); expect(box.checked).toBe(true);
  box.click(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/registration','PUT',{enabled:false});
  expect(root().textContent).toMatch(/username and password/i);
});

test('provider updates preserve a saved secret and roll back a rejected sign-up toggle',async () => {
  const ctx=context();
  const settings={enabled:true,clientId:'existing',secretConfigured:true,allowedOrganizations:[]};
  ctx.api.mockResolvedValueOnce(settings);
  await mount(root(),ctx);
  const box=root().querySelector('[name=registration]');
  ctx.api.mockRejectedValueOnce(new Error('Access denied'));
  box.click(); await Promise.resolve(); await Promise.resolve();
  expect(box.checked).toBe(true);
  await Promise.resolve();
  expect(root().textContent).toContain('Access denied');
  root().querySelector('#configure').click();
  root().querySelector('[name=organizations]').value='team';
  ctx.api.mockResolvedValueOnce({...settings,allowedOrganizations:['team']}).mockResolvedValueOnce({...settings,allowedOrganizations:['team']});
  root().querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));
  await Promise.resolve(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/authentication-providers/github','PATCH',{allowedOrganizations:['team']});
});

test('enabling GitHub requires a client ID and a secret before settings can be sent', async () => {
  const ctx = context();
  ctx.api.mockResolvedValueOnce({enabled:false,secretConfigured:false,allowedOrganizations:[]});
  await mount(root(),ctx);
  root().querySelector('#configure').click();
  root().querySelector('[name=enabled]').click();
  root().querySelector('[type=submit]').click();
  await Promise.resolve(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledTimes(1);
  expect(root().querySelector('[name=clientId]').getAttribute('aria-invalid')).toBe('true');
  expect(root().querySelector('[name=clientSecret]').getAttribute('aria-invalid')).toBe('true');
  expect(root().querySelector('[name=clientSecret]')).toBeTruthy();
});

test('reports a coordinator configuration issue without exposing the saved secret', async () => {
  const ctx=context();
  ctx.api.mockResolvedValue({enabled:true,available:false,secretConfigured:true,allowedOrganizations:[],
    status:'Replace the saved client secret using the current encryption key.'});
  await mount(root(),ctx);
  expect(root().querySelector('#state').textContent).toBe('Unavailable');
  expect(root().querySelector('#summary').textContent).toContain('Replace the saved client secret');
  expect(root().querySelector('[name=clientSecret]').value).toBe('');
});
