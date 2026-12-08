import { it } from './fixtures/coordinator.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('shows administrator provisioning outcomes and reservation history', async ({coordinator:c,actorCalled,page}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin));
  const detailRequests: string[] = [];
  page.on('request', request => {
    if (request.url().includes('/audit/op-1')) detailRequests.push(request.url());
  });
  await page.route('**/api/v1/provisioning/audit?*',route=>route.fulfill({json:[
    {id:'op-1',poolId:'pool',sessionId:'build',kind:'ACCEPTED',operationOutcome:'WAITING',initiator:'launcher',requested:2,registered:1}]}));
  await page.route('**/api/v1/provisioning/audit/op-1/reservations?*',route=>route.fulfill({json:[
    {id:'res-2',state:'UNKNOWN',firstInconclusiveAt:50,nextRetryAt:1050},
    {id:'res-1',state:'TERMINAL',workerId:'worker-1',handle:'17',terminatedAt:120}]}));
  await page.route('**/api/v1/provisioning/audit/op-1?*',route=>route.fulfill({json:new URL(route.request().url()).searchParams.get('reservationId') === 'res-1' ? [] : [
    {sequence:1,reservationId:'res-2',source:'PROVIDER',attempt:1,step:'PROVIDER_OBSERVED',outcome:'FAILED',diagnostic:'ACCESS_DENIED',occurredAt:100}]}));
  await actorCalled(administrator).attemptsTo(open(c.url,'provisioning-audit'));
  await it.expect(page.getByRole('heading',{name:'Provisioning audit log'})).toBeVisible();
  const operation = page.getByRole('button',{name:/op-1/});
  await it.expect(page.getByText('Select an operation to view its history.')).toBeVisible();
  await Promise.all([
    page.waitForResponse(response => response.url().includes('operationOutcome=WAITING')),
    page.getByRole('combobox',{name:'Outcome'}).selectOption('WAITING'),
  ]);
  await it.expect(operation).toHaveAttribute('aria-pressed','false');
  it.expect(detailRequests).toEqual([]);
  await operation.click();
  await it.expect(page.locator('.first-failure')).toContainText('Check the saved credential');
  await it.expect(page.getByText('Requested 2 · Registered 1')).toBeVisible();
  await page.locator('.audit-step summary').filter({hasText:'Provider observed'}).click();
  await it.expect(page.getByText('Source · Provider')).toBeVisible();
  await page.locator('.audit-reservation summary').filter({hasText:'res-2'}).click();
  await it.expect(page.getByText(/First inconclusive observation/)).toBeVisible();
  await page.getByRole('combobox',{name:'Reservation',exact:true}).selectOption('res-1');
  await it.expect(page.getByText('Source · Provider')).toBeHidden();
});

it('pages operations, reservations and steps independently and resets search', async ({coordinator:c,actorCalled,page}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin), signIn(c.url,c.admin));
  const operations = Array.from({length:40}, (_, i) => ({id:'op-' + i, poolId:'local', kind:'DEMAND', requested:12, registered:12}));
  const slots = Array.from({length:12}, (_, i) => ({id:'slot-' + i, state:'TERMINAL', terminatedAt:1}));
  const steps = Array.from({length:50}, (_, i) => ({sequence:i+1, step:'REGISTERED', outcome:'PASSED', occurredAt:i}));
  await page.route('**/api/v1/provisioning/audit?*', route => {
    const q = new URL(route.request().url()).searchParams;
    const offset = Number(q.get('offset'));
    const matches = operations.filter(op => !q.get('q') || op.id === q.get('q'));
    return route.fulfill({json:matches.slice(offset, offset + Number(q.get('limit')))});
  });
  await page.route('**/audit/op-20/reservations?*', route => {
    const q = new URL(route.request().url()).searchParams;
    const offset = Number(q.get('offset'));
    return route.fulfill({json:slots.slice(offset, offset + Number(q.get('limit')))});
  });
  await page.route('**/audit/op-20?*', route => {
    const q = new URL(route.request().url()).searchParams;
    if (q.get('outcome') === 'FAILED') return route.fulfill({json:[]});
    return route.fulfill({json:steps.filter(s => s.sequence > Number(q.get('after'))).slice(0,Number(q.get('limit')))});
  });
  await actor.attemptsTo(open(c.url,'provisioning-audit'));
  const pager = (name:string) => page.getByRole('navigation',{name:name + ' pagination'});
  await pager('Operations').getByRole('button',{name:'Next'}).click();
  await it.expect(pager('Operations')).toContainText('21–40');
  await it.expect(pager('Operations').getByRole('button',{name:'Next'})).toBeDisabled();
  await page.getByRole('button',{name:/op-20/}).click();
  await it.expect(page.locator('.audit-step')).toHaveCount(25);
  await pager('Steps').getByRole('button',{name:'Next'}).click();
  await it.expect(pager('Steps')).toContainText('26–50');
  await it.expect(pager('Steps').getByRole('button',{name:'Next'})).toBeDisabled();
  await pager('Reservations').getByRole('button',{name:'Next'}).click();
  await it.expect(page.locator('.audit-reservation')).toHaveCount(2);
  await pager('Steps').getByRole('button',{name:'Previous'}).click();
  await it.expect(pager('Steps')).toContainText('1–25');
  await it.expect(pager('Reservations')).toContainText('11–12');
  await page.getByRole('searchbox').fill('op-1');
  await page.getByRole('button',{name:'Search',exact:true}).click();
  await it.expect(page.locator('.audit-case')).toHaveCount(1);
  await it.expect(pager('Operations').getByRole('button',{name:'Previous'})).toBeDisabled();
});
