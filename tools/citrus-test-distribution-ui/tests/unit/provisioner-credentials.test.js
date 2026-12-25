import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/admin/provisioner-credentials.js';
import { context,root,value,submit } from './screen.js';
test('a pool administrator can delegate the first pool by exact name from an empty installation',async()=>{
  const ctx=context();ctx.api.mockResolvedValueOnce([]).mockResolvedValueOnce([]).mockResolvedValueOnce([]).mockResolvedValueOnce({clientId:'one',clientSecret:'shown'});
  await mount(root(),ctx);root().querySelector('#issue').click();value('name','Pool automation'); value('poolNames','Local Docker');await submit();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/provisioner-credentials','POST',{name:'Pool automation',poolIds:[],poolNames:['Local Docker']});
  expect(root().textContent).toContain('shown');
  ctx.api.mockImplementation(() => new Promise(() => {}));
  [...root().querySelectorAll('button')].find(button => button.textContent === 'Done').click();
  expect(root().querySelector('#newSecret').textContent).toBe('');
});

test('finds an instance credential by client ID and refreshes its status after confirmed revocation',async () => {
  const ctx=context();
  const entries=['client-a','client-b'].map(clientId=>({clientId,name:'Team pool',issuer:'admin',poolIds:['one'],poolNames:[],status:'Active'}));
  ctx.api.mockResolvedValueOnce([]).mockResolvedValueOnce(entries).mockResolvedValueOnce([]);
  await mount(root(),ctx);
  const query=root().querySelector('[type=search]');
  query.value='client-b'; query.dispatchEvent(new Event('input'));
  expect([...root().querySelectorAll('article:not([hidden]) code')].map(el=>el.textContent)).toEqual(['client-b']);
  const revoke=root().querySelector('article button');
  revoke.click(); root().querySelector('#confirm [data-dismiss]').click();
  expect(ctx.api).toHaveBeenCalledTimes(3);
  revoke.click();
  expect(root().querySelector('#target').textContent).toContain('client-b');
  expect(root().querySelector('#target').textContent).toContain('one');
  ctx.api.mockResolvedValueOnce(null).mockResolvedValueOnce([]).mockResolvedValueOnce([{...entries[1],status:'Revoked'}]).mockResolvedValueOnce([]);
  root().querySelector('#revoke').click();
  await Promise.resolve(); await Promise.resolve(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/provisioner-credentials/client-b','DELETE');
  expect(root().querySelector('article .status').textContent).toBe('Revoked');
});

const pools=[{poolId:'own',displayName:'Own machines',provisioningRevision:null},{poolId:'cloud',displayName:'Hosted',provisioningRevision:1}];
const find=selector=>root().querySelector(selector);
const choosable=()=>[...root().querySelectorAll('#choices label:not([hidden])')].map(el=>el.textContent.trim());
const kind=name=>find('[name=kind][value='+name+']').click();

test('issues an autoscaler key for independent pools only',async () => {
  const ctx=context();
  ctx.api.mockResolvedValueOnce(pools).mockResolvedValueOnce([]).mockResolvedValueOnce([])
    .mockResolvedValueOnce({id:'1',keyPrefix:'ctas_abcdefgh',key:'ctas_abcdefgh_secret'});
  await mount(root(),ctx);
  find('#issue').click();
  expect(find('[name=kind]:checked').value).toBe('provisioner');
  expect(choosable()).toEqual(['Own machines','Hosted']);
  // Choices made for a provisioner must not reach the autoscaler key.
  find('[name=poolId][value=cloud]').click();
  value('poolNames','nightly');
  kind('autoscaler');
  expect(choosable()).toEqual(['Own machines']);
  expect(find('[name=poolNames]').closest('label').hidden).toBe(true);
  value('name',' Scaler ');
  find('[name=poolId][value=own]').click();
  await submit();
  expect(ctx.api).toHaveBeenLastCalledWith('/api/admin/autoscaler-keys','POST',{name:'Scaler',poolIds:['own']});
  expect(find('#reveal').open).toBe(true);
  expect(find('#newId').textContent).toBe('ctas_abcdefgh');
  expect(find('#newSecret').textContent).toBe('ctas_abcdefgh_secret');
  ctx.api.mockImplementation(() => new Promise(() => {}));
  [...root().querySelectorAll('button')].find(button => button.textContent === 'Done').click();
  expect(root().innerHTML).not.toContain('_secret');
  expect(root().textContent).not.toContain('ctas_abcdefgh_secret');
});

test('lists both kinds with their type and revokes through the matching route',async () => {
  const ctx=context();
  const provisioner={clientId:'client-a',name:'Builds',issuer:'admin',issuedAt:'2026-01-02T00:00:00Z',poolIds:['own'],poolNames:[],status:'Active'};
  const key={id:'key/1',name:'Scaler',keyPrefix:'ctas_abcdefgh',issuer:'admin',issuedAt:'2026-01-01T00:00:00Z',poolIds:['own'],status:'Active'};
  ctx.api.mockResolvedValueOnce(pools).mockResolvedValueOnce([provisioner]).mockResolvedValueOnce([key]);
  await mount(root(),ctx);
  const rows=()=>[...root().querySelectorAll('article')];
  expect(rows().map(row=>[row.querySelector('code').textContent,row.querySelector('.kind').textContent]))
    .toEqual([['ctas_abcdefgh','Autoscaler key'],['client-a','Provisioner']]);
  const query=find('#query');
  query.value='CTAS_ABC'; query.dispatchEvent(new Event('input'));
  expect(rows().map(row=>row.querySelector('strong').textContent)).toEqual(['Scaler']);
  rows()[0].querySelector('button').click();
  expect(find('#target').textContent).toContain('ctas_abcdefgh');
  expect(find('#target').textContent).toContain('Own machines');
  expect(find('#confirm p:not([hidden])').textContent.replace(/\s+/g,' ').trim())
    .toBe('The autoscaler loses access immediately. Running workers are not affected.');
  ctx.api.mockResolvedValueOnce(null).mockResolvedValueOnce(pools).mockResolvedValueOnce([provisioner])
    .mockResolvedValueOnce([{...key,status:'Revoked'}]);
  find('#revoke').click();
  await Promise.resolve(); await Promise.resolve(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/autoscaler-keys/key%2F1','DELETE');
  expect(root().querySelector('article .status').textContent).toBe('Revoked');
});

test('a refusal of the chosen pools goes when the pools or the type change',async () => {
  const ctx=context();
  ctx.api.mockResolvedValueOnce(pools).mockResolvedValueOnce([]).mockResolvedValueOnce([])
    .mockRejectedValue(Object.assign(new Error('That pool was just removed.'),{field:'poolIds'}));
  await mount(root(),ctx);
  find('#issue').click();
  value('name','Scaler');
  const error=()=>[...root().querySelectorAll('[data-field-error]:not([hidden])')].map(el=>el.textContent);
  const refuse=async () => {
    await submit(); await Promise.resolve();
    expect(error()).toEqual(['That pool was just removed.']);
  };
  find('[name=poolId][value=own]').click();
  await refuse();
  find('[name=poolId][value=cloud]').click();
  expect(error()).toEqual([]);
  expect(find('[name=poolIds]').hasAttribute('aria-invalid')).toBe(false);
  await refuse();
  kind('autoscaler');
  expect(error()).toEqual([]);
});
