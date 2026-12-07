import { it } from './fixtures/coordinator.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('shows administrator provisioning outcomes and reservation history', async ({coordinator:c,actorCalled,page}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin));
  await page.route('**/api/v1/provisioning/audit?*',route=>route.fulfill({json:[
    {id:'op-1',poolId:'pool',sessionId:'build',kind:'ACCEPTED',initiator:'launcher',requested:2,registered:1}]}));
  await page.route('**/api/v1/provisioning/audit/op-1/reservations',route=>route.fulfill({json:[
    {id:'res-2',state:'UNKNOWN',firstInconclusiveAt:50,nextRetryAt:1050},
    {id:'res-1',state:'TERMINAL',workerId:'worker-1',handle:'17',terminatedAt:120}]}));
  await page.route('**/api/v1/provisioning/audit/op-1?*',route=>route.fulfill({json:[
    {sequence:1,reservationId:'res-2',source:'PROVIDER',attempt:1,step:'PROVIDER_OBSERVED',outcome:'FAILED',diagnostic:'ACCESS_DENIED',occurredAt:100}]}));
  await actorCalled(administrator).attemptsTo(open(c.url,'provisioning-audit'));
  await it.expect(page.getByRole('heading',{name:'Provisioning audit log'})).toBeVisible();
  await it.expect(page.getByText('Requested 2 · Registered 1')).toBeVisible();
  await page.locator('.audit-step summary').filter({hasText:'res-2 · Provider observed'}).click();
  await it.expect(page.getByText('Source · Provider')).toBeVisible();
  await it.expect(page.getByText(/First inconclusive observation/)).toBeVisible();
  await page.getByRole('combobox',{name:'Reservation',exact:true}).selectOption('res-1');
  await it.expect(page.getByText('Source · Provider')).toBeHidden();
});
