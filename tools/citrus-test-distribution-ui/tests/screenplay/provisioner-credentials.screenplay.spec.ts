import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text, ModalDialog } from '@serenity-js/web';
import { BrowseTheWebWithPlaywright } from '@serenity-js/playwright';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link, dialogButton, credentialAction } from './ui/account';
import { screenTitle, feedback, dialogTitle } from './questions/screen';

it('an administrator reserves a first pool and revokes its provisioner',async ({coordinator:c,actorCalled,page,request,browser})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'provisioners'),
    Wait.until(screenTitle(),equals('Pool credentials')),Click.on(button('Issue credential')),Enter.theValue('Compose').into(field('name')),
    Enter.theValue('Local Docker').into(field('poolNames')),Click.on(dialogButton('Issue credential')),
    Wait.until(dialogTitle(),equals('Credential issued')));
  const [id,secret]=await page.locator('#reveal[open] code').allTextContents();
  const exchange=()=>request.post(c.url+'/token',{headers:{Authorization:'Basic '+Buffer.from(id+':'+secret).toString('base64')},form:{grant_type:'client_credentials'}});
  const token=(await (await exchange()).json()).access_token;
  const headers={Authorization:'Bearer '+token};
  const create=()=>request.post(c.url+'/api/v1/agent-pools',{headers,data:{displayName:'Local Docker'}});
  const pool=(await (await create()).json()).pool.poolId;
  it.expect((await (await create()).json()).pool.poolId).toBe(pool);
  const csrf = {'X-CSRF-Token':(await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const otherPool = (await (await page.request.post(c.url+'/api/v1/agent-pools',{headers:csrf,data:{displayName:'Independent'}})).json()).pool.poolId;
  it.expect((await request.get(c.url+'/api/v1/agent-pools/'+otherPool,{headers})).status()).toBe(403);
  const issued = await request.post(c.url+'/api/v1/agent-pools/'+pool+'/keys',{headers,data:{description:'Worker key'}});
  it.expect(issued.status()).toBe(201);
  const key = (await issued.json()).metadata.keyId;
  await request.post(c.url+'/api/register',{data:c.member});
  const users = await (await page.request.get(c.url+'/api/users')).json();
  const second = users.find((u:any)=>u.email===c.member.email);
  it.expect((await page.request.put(c.url+'/api/users/'+second.id,{headers:csrf,data:{authorities:['ROLE_ADMIN']}})).status()).toBe(200);
  const context = await browser.newContext();
  try {
    const tab = await context.newPage();
    const reviewer = actorCalled('Second administrator').whoCan(BrowseTheWebWithPlaywright.usingPage(tab));
    await reviewer.attemptsTo(signIn(c.url,c.member),open(c.url,'provisioners'),
      Wait.until(screenTitle(),equals('Pool credentials')));
    await it.expect(tab.getByRole('searchbox',{name:'Search by client ID or key ID'})).toBeVisible();
    await tab.getByRole('searchbox',{name:'Search by client ID or key ID'}).fill(id,{timeout:5000});
    await it.expect(tab.getByText(id,{exact:true})).toBeVisible();
    await reviewer.attemptsTo(Click.on(credentialAction(id,'Revoke')), Click.on(dialogButton('Revoke credential')));
    await it.expect.poll(async()=>(await exchange()).status()).toBe(401);
    it.expect((await request.get(c.url+'/api/v1/agent-pools',{headers})).status()).toBe(401);
    const keys = await (await page.request.get(c.url+'/api/v1/agent-pools/'+pool+'/keys')).json();
    it.expect(keys.find((entry:any)=>entry.keyId===key)?.revokedAt).toBeNull();
  } finally {await context.close();}
});

it('an administrator issues and revokes an autoscaler key',async ({coordinator:c,actorCalled,page,request})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin));
  const csrf = {'X-CSRF-Token':(await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const pool = (await (await page.request.post(c.url+'/api/v1/agent-pools',
    {headers:csrf,data:{displayName:'Scaled pool',minWorkers:1,maxWorkers:5}})).json()).pool.poolId;
  await actor.attemptsTo(open(c.url,'provisioners'),Wait.until(screenTitle(),equals('Pool credentials')),
    Click.on(button('Issue credential')));
  await page.getByRole('radio',{name:/^Autoscaler key/}).check();
  await page.getByRole('textbox',{name:'Credential label'}).fill('Release autoscaler');
  await page.getByRole('checkbox',{name:'Scaled pool'}).check();
  await actor.attemptsTo(Click.on(dialogButton('Issue credential')),Wait.until(dialogTitle(),equals('Credential issued')));
  const [id,key]=await page.locator('#reveal[open] code').allTextContents();
  const headers={Authorization:'Bearer '+key};
  const demand=()=>request.get(c.url+'/api/v1/agent-pools/'+pool+'/demand',{headers});
  it.expect((await demand()).status()).toBe(200);
  it.expect((await request.get(c.url+'/api/v1/agent-pools',{headers})).status()).toBe(403);
  await page.keyboard.press('Escape');
  await it.expect(page.getByRole('dialog')).toHaveCount(0);
  await it.expect(page.locator('article.record').filter({hasText:id})).toContainText('Autoscaler key');
  it.expect(await page.content()).not.toContain(key);
  it.expect(page.url()).not.toContain(key);
  await page.getByRole('searchbox').fill(id);
  await actor.attemptsTo(Click.on(credentialAction(id,'Revoke')), Click.on(dialogButton('Revoke credential')));
  await it.expect.poll(async()=>(await demand()).status()).toBe(401);
});
