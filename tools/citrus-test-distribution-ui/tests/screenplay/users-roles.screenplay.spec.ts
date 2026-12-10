import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, ModalDialog } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link, dialogButton } from './ui/account';
import { screenTitle, feedback, dialogTitle } from './questions/screen';

it('administrators can search, change a role and reset local passwords',async ({coordinator:c,actorCalled,page,request})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin));
  it.expect((await request.post(c.url+'/api/register',{data:{...c.member,firstName:'Searchable'}})).status()).toBe(200);
  await actor.attemptsTo(signIn(c.url,c.admin),open(c.url,'users'),Wait.until(screenTitle(),equals('User Management')));
  await page.getByRole('searchbox').fill('searchab');
  await page.getByLabel('Filter by role').selectOption('ROLE_MEMBER');
  await page.getByRole('row').filter({hasText:c.member.email}).getByRole('button',{name:'Edit',exact:true}).click();
  await actor.attemptsTo(Wait.until(dialogTitle(),equals('Edit user')));
  await page.locator('[name=role]').selectOption('ROLE_MAINTAINER');
  const password=c.member.password+'-reset';
  await actor.attemptsTo(Enter.theValue(Masked.valueOf(password)).into(field('password')),Click.on(dialogButton('Save changes')));
  await it.expect(page.getByRole('dialog')).toHaveCount(0);
  const login=await request.post(c.url+'/api/authenticate',{form:{username:c.member.email,password}});
  it.expect(login.status()).toBe(200);
  it.expect((await (await request.get(c.url+'/api/account')).json()).authorities).toEqual(['ROLE_MAINTAINER']);
});

it('team roles share runs and logs while mutations follow the current role',async ({coordinator:c,actorCalled,page,browser}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'users'),Wait.until(screenTitle(),equals('User Management')));
  const admin = page.request;
  const a = await (await admin.get(c.url+'/api/account')).json();
  const adminHeaders = {'X-CSRF-Token':a.csrfToken};
  const guest = await browser.newContext();
  try {
    const api = guest.request;
    await api.post(c.url+'/api/register',{data:c.member});
    await api.post(c.url+'/api/authenticate',{form:{username:c.member.email,password:c.member.password}});
    const user = await (await api.get(c.url+'/api/account')).json();
    const headers = {'X-CSRF-Token':user.csrfToken};
    const runs = c.url+'/api/v1/sessions';
    const ownerRun = (await (await admin.post(runs,{headers:adminHeaders,data:{projectName:'Other user'}})).json()).sessionId;
    const run = runs+'/'+ownerRun;
    it.expect((await api.get(run)).status()).toBe(200);
    it.expect((await api.get(run+'/test-logs')).status()).toBe(200);
    it.expect((await api.get(c.url+'/api/v1/tests/history')).status()).toBe(200);
    it.expect((await api.post(runs,{headers,data:{projectName:'Member run'}})).status()).toBe(201);
    const abort = () => api.post(run+'/abort',{headers,data:{}});
    const drain = () => api.post(c.url+'/api/v1/workers/absent/drain',{headers,data:{}});
    it.expect((await abort()).status()).toBe(403);
    it.expect((await drain()).status()).toBe(403);
    const tab = await guest.newPage();
    await tab.goto(c.url+'/ui/index.html#users');
    await it.expect(tab.getByRole('heading',{name:'Access denied'})).toBeVisible();
    const edit = (id:string,data:object) => admin.put(c.url+'/api/users/'+id,{headers:adminHeaders,data});
    it.expect((await edit(a.id,{activated:false})).status()).toBe(409);
    it.expect((await edit(user.id,{authorities:['ROLE_MAINTAINER']})).status()).toBe(200);
    it.expect((await abort()).status()).toBeLessThan(300);
    it.expect((await drain()).status()).toBe(404);
    it.expect((await edit(user.id,{activated:false})).status()).toBe(200);
    it.expect((await api.get(run)).status()).toBe(401);
  } finally { await guest.close(); }
});

it('an admin filters inactive members, cancels deletion and restores the list',async ({coordinator:c,actorCalled,page,request}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin));
  await request.post(c.url+'/api/register',{data:{...c.member,firstName:'Findable'}});
  await actor.attemptsTo(signIn(c.url,c.admin),open(c.url,'users'),Wait.until(screenTitle(),equals('User Management')));
  const headers={'X-CSRF-Token':(await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const users=await (await page.request.get(c.url+'/api/users')).json();
  const id=users.find((u:any)=>u.email===c.member.email).id;
  it.expect((await page.request.put(c.url+'/api/users/'+id,{headers,data:{activated:false}})).status()).toBe(200);
  await page.reload();
  await page.getByRole('searchbox').fill('indab');
  await page.getByLabel('Filter by role').selectOption('ROLE_MEMBER');
  await actor.attemptsTo(Click.on(button('Inactive')));
  await actor.attemptsTo(Click.on(button('Edit')),Wait.until(dialogTitle(),equals('Edit user')));
  await actor.attemptsTo(ModalDialog.dismissNext(),Click.on(button('Delete user')),Click.on(button('Cancel')),
    Wait.until(screenTitle(),equals('User Management')),Click.on(button('All users')));
  await page.getByRole('searchbox').fill('');
  await page.getByLabel('Filter by role').selectOption('');
  await it.expect(page.locator('tbody tr')).toHaveCount(2);
});

it('administrators see the GitHub sign-in method and direct password reset is refused', async ({coordinator:c,actorCalled,page,browser}) => {
  const admin = actorCalled(administrator);
  await admin.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),configureGitHub(c.url));
  const github = await browser.newContext();
  try {
    const tab = await github.newPage();
    await tab.goto(c.url+'/oauth2/authorization/github');
    const user = await (await tab.request.get(c.url+'/api/account')).json();
    await admin.attemptsTo(open(c.url,'users'),Wait.until(screenTitle(),equals('User Management')));
    await page.getByRole('searchbox').fill(user.email);
    await admin.attemptsTo(Click.on(button('Edit')),Wait.until(dialogTitle(),equals('Edit user')));
    await it.expect(page.getByText('This user signs in with GitHub.')).toBeVisible();
    await it.expect(page.locator('[name=password]')).toHaveCount(0);
    const session = await (await page.request.get(c.url+'/api/account')).json();
    const reset = await page.request.put(c.url+'/api/users/'+user.id,{headers:{'X-CSRF-Token':session.csrfToken},
      data:{password:c.member.password,firstName:'Should not change'}});
    it.expect(reset.status()).toBe(409);
    it.expect((await (await tab.request.get(c.url+'/api/account')).json()).firstName).toBe('GitHub');
  } finally { await github.close(); }
});
