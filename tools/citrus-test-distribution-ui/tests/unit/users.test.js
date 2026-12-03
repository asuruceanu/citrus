import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/admin/users.js';
import { context, root } from './screen.js';
test('user search filters the loaded list without refetching',async () => {
  const ctx=context();
  ctx.api.mockResolvedValueOnce([{id:'one',email:'alice@example.org',firstName:'Alice',lastName:'',activated:true,
    authorities:['ROLE_MEMBER'],canResetPassword:true},{id:'two',email:'bob@example.org',firstName:'Bob',lastName:'',
    activated:false,authorities:['ROLE_ADMIN'],canResetPassword:false}]);
  await mount(root(),ctx);
  const input=root().querySelector('[type=search]'); input.value=' BOB '; input.dispatchEvent(new Event('input'));
  expect(root().textContent).toContain('bob@example.org'); expect(root().textContent).not.toContain('alice@example.org');
  expect(ctx.api).toHaveBeenCalledTimes(1);
});

test('GitHub-only edits omit reset controls and expose transactional errors without dropping edits', async () => {
  const ctx=context();
  const github={id:'one',email:'octo@example.org',firstName:'Octo',lastName:'',activated:true,authorities:['ROLE_MEMBER'],canResetPassword:false};
  ctx.api.mockResolvedValueOnce([github]);
  await mount(root(),ctx);
  root().querySelector('.directory-entry button').click();
  expect(root().textContent).toContain('This user signs in with GitHub.');
  expect(root().querySelector('[name=password]')).toBeNull();
  ctx.api.mockRejectedValueOnce(Object.assign(new Error('Conflicting edit'),{status:409}));
  root().querySelector('[type=submit]').click();
  await Promise.resolve(); await Promise.resolve();
  expect(root().textContent).toContain('Conflicting edit');
  expect(root().querySelector('[name=firstName]').value).toBe('Octo');
});

test('filters combine and clearing them restores the original list without a request', async () => {
  const ctx = context();
  ctx.api.mockResolvedValueOnce([
    {id:'first',email:'one@example.org',firstName:'Lee',lastName:'Bell',authorities:['ROLE_ADMIN'],activated:true},
    {id:'second',email:'two@example.org',firstName:'Lee',lastName:'Lake',authorities:['ROLE_MEMBER'],activated:false},
  ]);
  await mount(root(),ctx);
  function set(selector,value,type) {
    const control = root().querySelector(selector);
    control.value = value;
    control.dispatchEvent(new Event(type));
  }
  set('[type=search]',' lee ','input');
  set('[aria-label="Filter by role"]','ROLE_MEMBER','change');
  root().querySelector('.seg button:last-child').click();
  expect(root().querySelectorAll('.directory-entry')).toHaveLength(1);
  expect(root().querySelector('.directory-entry').textContent).toContain('two@example.org');
  set('[type=search]','absent','input');
  expect(root().textContent).toContain('No matching users');
  root().querySelector('#clear').click();
  expect(root().querySelectorAll('.directory-entry')).toHaveLength(2);
  expect(ctx.api).toHaveBeenCalledTimes(1);
});

test('editing yourself preserves role and activation and omits deletion', async () => {
  const ctx = context();
  ctx.account.id='self';
  ctx.api.mockResolvedValueOnce([{...ctx.account,activated:true,canResetPassword:true}]);
  await mount(root(),ctx);
  root().querySelector('.directory-entry button').click();
  expect(root().querySelector('[name=role]').disabled).toBe(true);
  expect(root().querySelector('[name=active]').disabled).toBe(true);
  expect(root().querySelector('[name=password]')).toBeTruthy();
  expect(root().querySelector('.destructive').hidden).toBe(true);
});
