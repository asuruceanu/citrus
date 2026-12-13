import { emailError, nameRules, confirmation } from './validation.js';
import { page, submit, copy, passwordError, githubChoice } from './page.js';

export function registration(root, ctx, initial) {
  if (!initial && !ctx.info.registration.enabled) return ctx.navigate('login');
  const find = page(root, initial ? 'setup' : 'register');
  if (!initial) githubChoice(find, ctx.info.github.enabled);
  submit(
    find('form'),
    root,
    { email: emailError, ...nameRules, password: passwordError, confirmPassword: confirmation('password') },
    async (data) => {
      try {
        const issued = await ctx.api(initial ? '/api/setup/admin' : '/api/register', 'POST', {
          email: data.email,
          password: data.password,
          firstName: data.firstName,
          lastName: data.lastName,
        });
        find('#registration').remove();
        find('#intro')?.remove();
        find('#title').textContent = initial ? 'Administrator created' : 'Account created';
        find('#identifier').textContent = issued.clientId;
        find('#secret').textContent = issued.clientSecret;
        find('#success').hidden = false;
        copy(find('#copy'), () => find('#secret').textContent, find('#copy-feedback'));
        find('#result-title').focus();
      } catch (error) {
        if ((initial && error.status === 409) || (!initial && error.status === 403))
          return ctx.navigate('login');
        throw error;
      }
    },
  );
}
export function mount(root, ctx) {
  registration(root, ctx, false);
}
