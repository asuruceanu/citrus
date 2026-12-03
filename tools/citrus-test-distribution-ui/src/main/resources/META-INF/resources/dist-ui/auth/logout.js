import { page, identity, submit } from './page.js';
export function mount(root, ctx) {
  const find = page(root, 'logout'),
    who = identity(ctx.account);
  find('.portrait').textContent = who.initials;
  find('.session-account strong').textContent = who.name;
  find('.session-account small').textContent = ctx.account.email;
  find('#cancel').href = '#' + (ctx.lastAccountPage || 'profile');
  submit(find('form'), root, {}, async () => {
    await ctx.api('/api/logout', 'POST');
    ctx.signedOut();
  });
}
