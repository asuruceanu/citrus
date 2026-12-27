import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/account/profile.js';
import { context, root, value, submit } from './screen.js';

test('profile changes names and refreshes identity', async () => {
  const ctx=context(); mount(root(),ctx); value('firstName','Pat'); await submit();
  expect(ctx.api).toHaveBeenCalledWith('/api/account','POST',{ firstName:'Pat', lastName:'Lane' });
  expect(ctx.refreshIdentity).toHaveBeenCalled();
});

test('Save and Cancel are available only while a profile edit is pending', () => {
  mount(root(),context());
  const save=root().querySelector('#save'), cancel=root().querySelector('#cancel');
  expect(save.disabled).toBe(true);
  expect(cancel.hidden).toBe(true);
  value('firstName','Pat');
  root().querySelector('[name=firstName]').dispatchEvent(new Event('input',{bubbles:true}));
  expect(save.disabled).toBe(false);
  cancel.click();
  expect(root().querySelector('[name=firstName]').value).toBe('Ada');
  expect(root().querySelector('[name=email]').value).toBe('owner@example.org');
  expect(save.disabled).toBe(true);
});
