import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/recovery.js';
import { context, root, value, submit } from './screen.js';

test('recovery is public help and sends no account mutation', async () => {
  const ctx=context();
  mount(root(),ctx);
  expect(root().textContent).toMatch(/administrator/i);
  expect(root().textContent).toContain('GitHub');
  expect(root().querySelector('a[href="#login"]')).not.toBeNull();
  expect(ctx.api).not.toHaveBeenCalled();
});

test('copying the visible checklist provides clipboard feedback and a manual fallback', async () => {
  const seen = [];
  Object.defineProperty(navigator,'clipboard',{configurable:true,value:{writeText: async text => {
    if (seen.length) throw new Error('Clipboard unavailable');
    seen.push(text);
  }}});
  mount(root(),context());
  const button = root().querySelector('button');
  button.click(); await Promise.resolve();
  expect(seen[0]).toContain('CTD instance: '+location.origin);
  expect(root().textContent).toContain('Checklist copied');
  button.click(); await Promise.resolve();
  expect(root().textContent).toContain('Select the displayed text and copy it manually.');
  delete navigator.clipboard;
});
