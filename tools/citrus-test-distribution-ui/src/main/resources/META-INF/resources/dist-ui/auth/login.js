import { addBackdrop } from './backdrop.js';
import { emailError } from './validation.js';
import { page, submit, githubChoice, notice } from './page.js';
export function mount(root, ctx) {
  const find = page(root, 'login');
  addBackdrop(root);
  githubChoice(find, ctx.info.github.enabled);
  if (!ctx.info.registration.enabled) find('#signup-line').remove();
  if (ctx.githubFailure) notice(root, 'GitHub sign-in wasn’t completed');
  submit(
    find('form'),
    root,
    { username: emailError, password: (value) => !value && 'Enter your password.' },
    async (data) => {
      await ctx.api(
        '/api/authenticate',
        'POST',
        new URLSearchParams({
          username: data.username,
          password: data.password,
          rememberMe: String(!!data.rememberMe),
        }),
      );
      await ctx.signedIn();
    },
  );
}
