import { equals, Ensure } from '@serenity-js/assertions';
import { Wait, Masked } from '@serenity-js/core';
import { Click, Enter, Text, ModalDialog } from '@serenity-js/web';
import { it } from './fixtures/coordinator.fixture';
import { administrator, member, visitor } from './actors';
import { setup, signIn, open, signOut, configureGitHub } from './tasks/accounts';
import { field, button, link, dialogButton } from './ui/account';
import { screenTitle, feedback, dialogTitle } from './questions/screen';

it('rotation preserves issued bearers and revocation closes both generations',async ({coordinator:c,actorCalled,page,request})=>{
  const actor=actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'api-credentials'),
    Wait.until(screenTitle(),equals('API credentials')),Click.on(button('Create credential')),Enter.theValue('CI').into(field('name')),
    Click.on(dialogButton('Create credential')),Wait.until(dialogTitle(),equals('API credential created')));
  const [id,secret]=await page.locator('#reveal[open] code').allTextContents();
  const exchange=(s:string)=>request.post(c.url+'/token',{headers:{Authorization:'Basic '+Buffer.from(id+':'+s).toString('base64')},form:{grant_type:'client_credentials'}});
  const token=(await (await exchange(secret)).json()).access_token;
  const create=(t:string)=>request.post(c.url+'/api/v1/sessions',{headers:{Authorization:'Bearer '+t,'X-CTD-Protocol':'1'},data:{projectName:'Browser CI'}});
  it.expect((await create(token)).status()).toBe(201);
  await actor.attemptsTo(Click.on(button('Done')));
  const row=page.locator('article').filter({has:page.getByText('CI',{exact:true})});
  await row.getByText('Rotate secret').click();
  await actor.attemptsTo(Click.on(dialogButton('Rotate secret')),Wait.until(dialogTitle(),equals('Secret rotated')));
  const fresh=(await page.locator('#reveal[open] code').allTextContents())[1];
  it.expect((await exchange(secret)).status()).toBe(401);
  const newToken=(await (await exchange(fresh)).json()).access_token;
  it.expect((await create(newToken)).status()).toBe(201);
  it.expect((await create(token)).status()).toBe(201);
  await actor.attemptsTo(Click.on(button('Done')));
  await row.getByText('Revoke').click(); await actor.attemptsTo(Click.on(dialogButton('Revoke credential')));
  await it.expect.poll(async()=>(await create(token)).status()).toBe(401);
  it.expect((await create(newToken)).status()).toBe(401);
});

it('restricted credentials and both rotated bearers honor their parent expiry', async ({coordinator:c,actorCalled,page,request}) => {
  const admin = actorCalled(administrator);
  await admin.attemptsTo(setup(c.url,c.admin), signIn(c.url,c.admin), open(c.url,'api-credentials'),
    Wait.until(screenTitle(), equals('API credentials')));
  const headers = {'X-CSRF-Token': (await (await page.request.get(c.url+'/api/account')).json()).csrfToken};
  const path = c.url + '/api/account/api-credentials';
  const create = (data:object) => page.request.post(path,{headers,data});
  it.expect((await create({name:'Empty',permissions:[]})).status()).toBe(400);
  const expiry = new Date(Date.now() + 60_000).toISOString();
  const issued = await (await create({name:'Timed',permissions:['runs.read','runs.submit'],expiresAt:expiry})).json();
  const listing = await (await page.request.get(path)).json();
  it.expect(listing.find((entry:any)=>entry.clientId===issued.clientId)?.scopeMode).toBe('RESTRICTED');
  it.expect((await request.post(c.url+'/api/register',{data:c.member})).status()).toBe(200);
  it.expect((await request.post(c.url+'/api/authenticate',{form:{username:c.member.email,password:c.member.password}})).status()).toBe(200);
  const memberHeaders = {'X-CSRF-Token':(await (await request.get(c.url+'/api/account')).json()).csrfToken};
  it.expect((await request.post(path,{headers:memberHeaders,data:{name:'Excessive',permissions:['providers.manage']}})).status()).toBe(400);
  it.expect((await request.post(path+'/'+issued.clientId+'/rotate',{headers:memberHeaders})).status()).toBe(404);
  it.expect((await request.delete(path+'/'+issued.clientId,{headers:memberHeaders})).status()).toBe(404);
  const exchange = (secret:string) => request.post(c.url+'/token',{
    headers:{Authorization:'Basic '+Buffer.from(issued.clientId+':'+secret).toString('base64')},form:{grant_type:'client_credentials'}});
  const initial = (await (await exchange(issued.clientSecret)).json()).access_token;
  const rotated = await (await page.request.post(path+'/'+issued.clientId+'/rotate',{headers})).json();
  const next = (await (await exchange(rotated.clientSecret)).json()).access_token;
  const run = (token:string) => request.post(c.url+'/api/v1/sessions',{headers:{Authorization:'Bearer '+token,'X-CTD-Protocol':'1'},data:{projectName:'Expiry check'}});
  it.expect((await run(initial)).status()).toBe(201);
  it.expect((await run(next)).status()).toBe(201);
  await c.advance(120_000);
  it.expect((await exchange(rotated.clientSecret)).status()).toBe(401);
  it.expect((await run(initial)).status()).toBe(401);
  it.expect((await run(next)).status()).toBe(401);
});
