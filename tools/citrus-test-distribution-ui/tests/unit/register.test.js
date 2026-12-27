import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/register.js';
import { context, root, value, submit } from './screen.js';

test('registration confirms the password and displays the issued credential once', async () => {
  const ctx = context();
  ctx.api.mockResolvedValue({clientId:'client', clientSecret:'once'});
  mount(root(), ctx);
  value('email','member@example.org'); value('password','Orange-Lemon123'); value('confirmPassword','wrong');
  await submit();
  expect(root().textContent).toContain('Passwords do not match');
  expect(ctx.api).not.toHaveBeenCalled();
  value('confirmPassword','Orange-Lemon123');
  await submit();
  expect(ctx.api).toHaveBeenCalledWith('/api/register', 'POST', { email:'member@example.org', password:'Orange-Lemon123', firstName:'', lastName:'' });
  expect(root().textContent).toContain('once');
});

test('GitHub registration always starts an unremembered attempt', () => {
  mount(root(), context());
  expect(root().querySelector('a[href^="/oauth2"]').getAttribute('href')).toMatch(/rememberMe=false$/);
});

test('closed registration redirects on entry or when an open form is submitted',async () => {
  const ctx = context();
  ctx.info.registration.enabled = false;
  mount(root(),ctx);
  expect(ctx.navigate).toHaveBeenCalledWith('login');
  ctx.info.registration.enabled = true;
  ctx.info.github.enabled = false;
  ctx.api.mockRejectedValueOnce(Object.assign(new Error('Closed'),{status:403}));
  mount(root(),ctx);
  expect(root().querySelector('a[href^="/oauth2"]')).toBeNull();
  value('email','visitor@example.org'); value('password','Orange-Lemon123'); value('confirmPassword','Orange-Lemon123');
  await submit();
  expect(ctx.navigate).toHaveBeenCalledTimes(2);
});

test.each(['Abcdefghijk12!', 'all-lowercase-123', 'ALL-UPPERCASE-123', 'No-digits-in-this',
  'MissingSymbol123', 'Whitespace Only123', 'Ab1!' + '🍋'.repeat(10), 'Ab1!' + '🍋'.repeat(18)])(
  'registration explains a rejected password before sending it (%#)', async password => {
    const ctx = context();
    mount(root(),ctx);
    value('email','member@example.org'); value('password',password); value('confirmPassword',password);
    await submit();
    expect(ctx.api).not.toHaveBeenCalled();
    expect(root().querySelector('[role=alert]').textContent).toMatch(/character|letter|symbol|number|shorter/i);
  });

test.each(['Orange-Lemon123', 'Äpfel-überall４２!', 'Aa1!' + '🍋'.repeat(17)])(
  'registration accepts a complete password at the supported boundaries (%#)', async password => {
    const ctx=context(); ctx.api.mockResolvedValue({clientId:'client',clientSecret:'once'});
    mount(root(),ctx);value('email','member@example.org');value('password',password);value('confirmPassword',password);
    await submit();
    expect(ctx.api).toHaveBeenCalledWith('/api/register','POST',expect.objectContaining({password}));
  });
