import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/logout.js';
import { context, root, value, submit } from './screen.js';

test('logout only clears identity after a successful response', async () => {
  const ctx=context();
  ctx.api.mockRejectedValueOnce(new Error('Unavailable'));
  mount(root(),ctx); await submit();
  expect(root().textContent).toContain('Unavailable');
  expect(ctx.signedOut).not.toHaveBeenCalled();
  await submit();
  expect(ctx.signedOut).toHaveBeenCalled();
});
