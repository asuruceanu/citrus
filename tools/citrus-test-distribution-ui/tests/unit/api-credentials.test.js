import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/account/api-credentials.js';
import { context, root, value, submit } from './screen.js';
test('dashboard requests an inherited API credential explicitly',async () => {
  const ctx=context();ctx.api.mockResolvedValueOnce([]).mockResolvedValueOnce({clientId:'ci',clientSecret:'issued'});
  await mount(root(),ctx); root().querySelector('#create').click(); value('name','CI'); await submit();
  expect(ctx.api).toHaveBeenCalledWith('/api/account/api-credentials','POST',{name:'CI',scopeMode:'INHERIT_USER'});
  expect(root().textContent).toContain('issued');
  ctx.api.mockImplementation(() => new Promise(() => {}));
  [...root().querySelectorAll('button')].find(button => button.textContent === 'Done').click();
  expect(root().querySelector('#secret').textContent).toBe('');
});

test('rotated secrets disappear on dismissal and a denied revocation retains the list', async () => {
  const ctx=context();
  const rows=[{id:'one',clientId:'one',name:'CI',scopeMode:'INHERIT_USER'}];
  const click=text=>[...root().querySelectorAll('button')].find(b=>b.textContent.trim()===text).click();
  ctx.api.mockResolvedValueOnce(rows).mockResolvedValueOnce({clientId:'one',clientSecret:'single-view'}).mockResolvedValueOnce(rows);
  await mount(root(),ctx);
  click('Rotate secret'); root().querySelector('#confirm').click(); await Promise.resolve();
  expect(root().textContent).toContain('single-view');
  click('Done'); await Promise.resolve();
  expect(root().textContent).not.toContain('single-view');
  click('Revoke'); root().querySelector('#decision [data-close]').click();
  expect(ctx.api.mock.calls.some(call=>call[1]==='DELETE')).toBe(false);
  ctx.api.mockRejectedValueOnce(new Error('Access denied'));
  click('Revoke'); root().querySelector('#confirm').click(); await Promise.resolve();
  await Promise.resolve();
  expect(root().textContent).toContain('Access denied');
  expect(root().textContent).toContain('CI');
});
