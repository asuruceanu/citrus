import { page, identity, submit } from './page.js';
export function mount(root, ctx) {
  const find = page(root, 'logout'),
    who = identity(ctx.account);
  find('.portrait').textContent = who.initials;
  find('.session-account strong').textContent = who.name;
  find('.session-account small').textContent = ctx.account.email;
  find('#cancel').href = '#' + (ctx.lastAccountPage || 'profile');
  submit(find('form'), root, {}, async () => {
    const remembered = await ctx.api('/api/session/resume');
    const headers = remembered?.available ? {'X-Resume-Token': remembered.resumeToken} : {};
    await ctx.api('/api/logout', 'POST', undefined, headers);
    ctx.signedOut();
  });
}
