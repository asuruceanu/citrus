import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/admin/provisioner-credentials.js';
import { context,root,value,submit } from './screen.js';
test('a pool administrator can delegate the first pool by exact name from an empty installation',async()=>{
  const ctx=context();ctx.api.mockResolvedValueOnce([]).mockResolvedValueOnce([]).mockResolvedValueOnce({clientId:'one',clientSecret:'shown'});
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
  ctx.api.mockResolvedValueOnce([]).mockResolvedValueOnce(entries);
  await mount(root(),ctx);
  const query=root().querySelector('[type=search]');
  query.value='client-b'; query.dispatchEvent(new Event('input'));
  expect([...root().querySelectorAll('article:not([hidden]) code')].map(el=>el.textContent)).toEqual(['client-b']);
  const revoke=root().querySelector('article button');
  revoke.click(); root().querySelector('#confirm [data-dismiss]').click();
  expect(ctx.api).toHaveBeenCalledTimes(2);
  revoke.click();
  expect(root().querySelector('#target').textContent).toContain('client-b');
  expect(root().querySelector('#target').textContent).toContain('one');
  ctx.api.mockResolvedValueOnce(null).mockResolvedValueOnce([]).mockResolvedValueOnce([{...entries[1],status:'Revoked'}]);
  root().querySelector('#revoke').click();
  await Promise.resolve(); await Promise.resolve(); await Promise.resolve();
  expect(ctx.api).toHaveBeenCalledWith('/api/admin/provisioner-credentials/client-b','DELETE');
  expect(root().querySelector('article .status').textContent).toBe('Revoked');
});
