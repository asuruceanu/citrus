/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
import { createHash } from 'node:crypto';
import type { Page } from '@playwright/test';
import { administrator } from './actors';
import { it } from './fixtures/coordinator.fixture';
import { open, setup, signIn } from './tasks/accounts';

const demandLine = (page: Page) => page.getByText(/^Demand (now:|is unavailable)/);

async function startPool(page: Page, name: string) {
  await page.getByRole('button', { name: 'Create Pool', exact: true }).click();
  await page.getByRole('textbox', { name: 'Pool name' }).fill(name);
  await page.getByText('Scheduling options', { exact: true }).click();
}

it('an administrator sets limits and sees the current demand', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'pools'));
  const editor = page.locator('#pool-editor');
  const minimum = editor.getByLabel('Minimum workers');
  const maximum = editor.getByLabel('Maximum workers');
  const manage = () => page.getByRole('row').filter({ hasText: 'Scaled pool' }).getByRole('button', { name: 'Manage' }).click();

  await startPool(page, 'Scaled pool');
  await it.expect(editor.getByRole('group', { name: 'Autoscaling limits' })).toBeVisible();
  await minimum.fill('1');
  await maximum.fill('20');
  await it.expect(editor.locator('#pool-limits-help')).toHaveText('Leave both empty if no autoscaler reads this pool. '
    + 'Set split-ahead headroom and execution slots too, so new workers find work.');
  await editor.getByRole('button', { name: 'Create pool', exact: true }).click();
  await manage();

  await it.expect(demandLine(page)).toHaveText('Demand now: 1 worker wanted (0 waiting, 0 running) · Limits 1 to 20');
  await it.expect(minimum).toHaveValue('1');
  await it.expect(maximum).toHaveValue('20');

  await minimum.fill('2');
  await editor.getByRole('button', { name: 'Save', exact: true }).click();
  await it.expect(demandLine(page)).toHaveText('Demand now: 2 workers wanted (0 waiting, 0 running) · Limits 2 to 20');

  const demandReads = '**/api/v1/agent-pools/*/demand';
  await page.route(demandReads, route => route.fulfill({ status: 503, body: 'Unavailable' }));
  await page.reload();
  await it.expect(demandLine(page)).toHaveText('Demand is unavailable right now.');
  await it.expect(minimum).toHaveValue('2');
  await it.expect(page.getByRole('alert')).toHaveCount(0);
  await page.unroute(demandReads);

  await minimum.fill('');
  await maximum.fill('');
  await editor.getByRole('button', { name: 'Save', exact: true }).click();
  await it.expect(demandLine(page)).toHaveCount(0);
  await page.reload();
  await it.expect(minimum).toHaveValue('');
  await it.expect(maximum).toHaveValue('');
  await it.expect(demandLine(page)).toHaveCount(0);
});

it('an on-demand pool offers no limits', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'pools'));
  await startPool(page, 'Hosted pool');
  const minimum = page.getByLabel('Minimum workers');
  await it.expect(minimum).toBeVisible();

  await page.getByRole('radio', { name: /On demand/ }).check();
  await it.expect(page.getByRole('textbox', { name: 'Pool name' })).toHaveValue('Hosted pool');
  await it.expect(page.getByRole('group', { name: 'Autoscaling limits' })).toHaveCount(0);
  await it.expect(minimum).toHaveCount(0);
  await it.expect(page.getByLabel('Maximum workers')).toHaveCount(0);
});

/** A file that stands in for the test runner: these builds never reach a worker. */
const runnerFile = Buffer.from('test runner');
const runnerDigest = createHash('sha256').update(runnerFile).digest('hex');

/** Calls the coordinator as the signed-in administrator, the way another tab would, and as a build with its own credential. */
async function asAdministrator(page: Page, url: string) {
  const { csrfToken } = await (await page.request.get(url + '/api/account')).json();
  const send = async (method: string, path: string, options: object) => {
    const response = await page.request.fetch(url + path, { method, ...options });
    it.expect(response.ok(), method + ' ' + path + ' returned ' + response.status()).toBe(true);
    return response;
  };
  const admin = async (method: string, path: string, data: unknown) =>
    (await send(method, path, { headers: { 'X-CSRF-Token': csrfToken }, data })).json();

  // Only an API credential may submit files, and every build sends its test runner.
  const credential = await admin('POST', '/api/account/api-credentials', { name: 'Demand build', scopeMode: 'INHERIT_USER' });
  const basic = Buffer.from(credential.clientId + ':' + credential.clientSecret).toString('base64');
  const token = await (await send('POST', '/token', {
    headers: { Authorization: 'Basic ' + basic }, form: { grant_type: 'client_credentials' },
  })).json();
  const headers = { Authorization: 'Bearer ' + token.access_token, 'X-CTD-Protocol': '3' };
  const build = async (path: string, data: unknown) => (await send('POST', '/api/v1/sessions' + path, { headers, data })).json();
  return {
    pool: async (displayName: string, minWorkers: number, maxWorkers: number): Promise<string> =>
      (await admin('POST', '/api/v1/agent-pools', { displayName, minWorkers, maxWorkers })).pool.poolId,
    rename: (poolId: string, displayName: string, limits?: { minWorkers: number; maxWorkers: number }) =>
      admin('PUT', '/api/v1/agent-pools/' + poolId, { displayName, ...limits }),
    startBuild: async (): Promise<string> => {
      const { sessionId } = await build('', { projectName: 'Demand build' });
      const { missing } = await build(`/${sessionId}/cache/missing`, { digests: [runnerDigest] });
      if (missing.length) {
        await send('PUT', `/api/v1/sessions/${sessionId}/cache/blobs/${runnerDigest}`, {
          headers: { ...headers, 'Content-Type': 'application/octet-stream' }, data: runnerFile,
        });
      }
      return sessionId;
    },
    submitWork: (sessionId: string, name: string) => build(`/${sessionId}/work`, {
      submissionId: name, moduleName: name,
      workUnits: [{ key: name + '.ExampleTest', className: name + '.ExampleTest', requiredCapabilities: {} }],
      runner: { contract: 1, artifacts: [
        { name: 'runner.jar', sha256: runnerDigest, sizeBytes: runnerFile.length, kind: 'JAR' }] },
    }),
    abortBuild: (sessionId: string) => build(`/${sessionId}/abort`, { reason: 'Test' }),
  };
}

async function signedIn(page: Page, url: string) {
  const coordinator = await asAdministrator(page, url);
  return {
    ...coordinator,
    openPool: async (poolId: string) => {
      // Start from a freshly loaded page after the new pools' own events have been sent,
      // so that nothing but the events a test causes can change what the page shows.
      await page.waitForTimeout(1500);
      // The query makes this a new page load rather than a change of hash.
      await page.goto(`${url}/ui/index.html?pool=${poolId}#pools/${poolId}`);
      await it.expect(page.getByText('Live SSE')).toBeVisible();
    },
  };
}

const counted = (waiting: number, wanted: string, limits: string) =>
  `Demand now: ${wanted} wanted (${waiting} waiting, 0 running) · Limits ${limits}`;
const poolRead = (poolId: string) => new RegExp(`/api/v1/agent-pools/${poolId}$`);
const demandRead = (poolId: string) => new RegExp(`/api/v1/agent-pools/${poolId}/demand$`);

it('the demand line follows builds while the pool page stays open', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 0, 20);
  await ctd.openPool(poolId);
  await it.expect(demandLine(page)).toHaveText(counted(0, '0 workers', '0 to 20'));
  await page.getByLabel('Display name').fill('Unsaved name');
  await page.waitForTimeout(500); // the reload that follows the stream opening is not a build's doing
  const reads: string[] = [];
  page.on('request', request => {
    const path = new URL(request.url()).pathname;
    if (path.startsWith('/api/v1/agent-pools')) reads.push(path);
  });

  const build = await ctd.startBuild();
  await ctd.submitWork(build, 'first');
  await it.expect(demandLine(page)).toHaveText(counted(1, '1 worker', '0 to 20'));
  await ctd.submitWork(build, 'second');
  await it.expect(demandLine(page)).toHaveText(counted(2, '2 workers', '0 to 20'));
  await ctd.abortBuild(build);
  await it.expect(demandLine(page)).toHaveText(counted(0, '0 workers', '0 to 20'));

  // Build events refresh the count only, and keep what the user is typing.
  it.expect(reads.filter(path => !path.endsWith('/demand'))).toEqual([]);
  await it.expect(page.getByLabel('Display name')).toHaveValue('Unsaved name');
});

it('a failed pool refresh does not leave the old count beside the error', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 1, 20);
  await ctd.openPool(poolId);
  await it.expect(demandLine(page)).toHaveText(counted(0, '1 worker', '1 to 20'));

  await page.route(poolRead(poolId), route => route.request().method() === 'GET'
    ? route.fulfill({ status: 503, body: 'Unavailable' }) : route.fallback());
  await ctd.rename(poolId, 'Renamed elsewhere');

  await it.expect(page.getByRole('alert')).toHaveText('Could not refresh worker pool (HTTP 503).');
  await it.expect(demandLine(page)).toHaveText('Demand is unavailable right now.');
});

it('saving limits removes the old count before the pool is read again', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 1, 20);
  await ctd.openPool(poolId);
  await it.expect(demandLine(page)).toHaveText(counted(0, '1 worker', '1 to 20'));

  let release = () => {};
  const held = new Promise<void>(resolve => { release = resolve; });
  await page.route(poolRead(poolId), async route => {
    if (route.request().method() === 'GET') await held;
    await route.fallback();
  });
  await page.getByLabel('Minimum workers').fill('3');
  const save = page.getByRole('button', { name: 'Save', exact: true });
  await save.click();
  await it.expect(save).toBeEnabled();
  await it.expect(demandLine(page)).toHaveCount(0);

  release();
  await it.expect(demandLine(page)).toHaveText(counted(0, '3 workers', '3 to 20'));
});

it('a slow demand read neither holds the page back nor follows the user to another pool', async ({
  coordinator: c, actorCalled, page,
}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  // Created first, so it has priority and waiting work is counted for it.
  await ctd.pool('Other pool', 3, 9);
  const slow = await ctd.pool('Slow pool', 1, 20);
  let slowReads = 0;
  let release = () => {};
  const held = new Promise<void>(resolve => { release = resolve; });
  let answered = () => {};
  const late = new Promise<void>(resolve => { answered = resolve; });
  await page.route(demandRead(slow), async route => {
    slowReads++;
    await held;
    await route.fulfill({ json: { wantedWorkers: 99, waitingPartitions: 99, runningPartitions: 0,
      minWorkers: 1, maxWorkers: 20 } }).catch(() => {});
    answered();
  });

  await ctd.openPool(slow);
  await it.expect(page.getByRole('heading', { name: 'Edit Pool' })).toBeVisible();
  await it.expect.poll(() => slowReads).toBe(1);
  await page.getByRole('button', { name: 'All Worker Pools' }).click();
  await page.getByRole('row').filter({ hasText: 'Other pool' }).getByRole('button', { name: 'Manage' }).click();
  await it.expect(demandLine(page)).toHaveText(counted(0, '3 workers', '3 to 9'));
  release();
  await late;

  // No read for the pool that was left, however many builds change demand.
  await ctd.submitWork(await ctd.startBuild(), 'later');
  await it.expect(demandLine(page)).toHaveText(counted(1, '3 workers', '3 to 9'));
  it.expect(slowReads).toBe(1);
});

it('a demand read that never answers is given up', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 1, 20);
  let reads = 0;
  await page.route(demandRead(poolId), route => { if (++reads > 1) return route.fallback(); });
  await page.clock.install();
  await ctd.openPool(poolId);
  await it.expect.poll(() => reads).toBe(1);

  await page.clock.fastForward(10_000);
  await it.expect(demandLine(page)).toHaveText('Demand is unavailable right now.');
  await ctd.submitWork(await ctd.startBuild(), 'after');
  await page.clock.fastForward(1000);
  await it.expect(demandLine(page)).toHaveText(counted(1, '1 worker', '1 to 20'));
});

it('a burst of partition changes reads demand about once a second and ends on the last count', async ({
  coordinator: c, actorCalled, page,
}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 0, 20);
  // Keep hold of the live stream: partition changes need running workers, so the test sends them itself.
  await page.addInitScript(() => {
    window.EventSource = class extends EventSource {
      constructor(url: string | URL) {
        super(url);
        Object.assign(window, { liveStream: this });
      }
    };
  });
  let waiting = 0;
  let reads = 0;
  await page.route(demandRead(poolId), route => {
    reads++;
    return route.fulfill({ json: { wantedWorkers: waiting, waitingPartitions: waiting, runningPartitions: 0,
      minWorkers: 0, maxWorkers: 20 } });
  });
  await ctd.openPool(poolId);
  await it.expect(demandLine(page)).toHaveText(counted(0, '0 workers', '0 to 20'));

  reads = 0;
  const started = Date.now();
  for (let change = 1; change <= 20; change++) {
    waiting = change;
    await page.evaluate(() => (window as unknown as { liveStream: EventSource }).liveStream.dispatchEvent(
      new MessageEvent('dashboard.updated', { data: '["partition.completed"]' })));
    await page.waitForTimeout(100);
  }
  await it.expect(demandLine(page)).toHaveText(counted(20, '20 workers', '0 to 20'));
  it.expect(reads).toBeGreaterThan(1);
  it.expect(reads).toBeLessThanOrEqual(Math.floor((Date.now() - started) / 1000) + 2);
});

/** Makes another change to the pools and waits until the open page has redrawn for it. */
async function redrawByLiveUpdate(page: Page, pool: (name: string, min: number, max: number) => Promise<string>,
  name: string) {
  const content = page.locator('.main-content');
  await content.evaluate(element => element.setAttribute('data-before-update', ''));
  await pool(name, 0, 1);
  await it.expect(page.locator('.main-content[data-before-update]')).toHaveCount(0);
}

it('a live update leaves the cursor where it was in a number field', async ({ coordinator: c, actorCalled, page }) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 1, 20);
  await ctd.openPool(poolId);

  for (const label of ['Minimum workers', 'Maximum workers', 'Split-ahead headroom']) {
    const field = page.getByRole('spinbutton', { name: label });
    await field.fill('');
    await field.pressSequentially('1');
    await redrawByLiveUpdate(page, ctd.pool, label + ' end');
    await it.expect(field).toBeFocused();
    await field.pressSequentially('5');
    await it.expect(field).toHaveValue('15');

    await field.press('ArrowLeft');
    await redrawByLiveUpdate(page, ctd.pool, label + ' middle');
    await field.pressSequentially('0');
    await it.expect(field).toHaveValue('105');
  }
});

it('a number field kept over a live update still edits and validates the current pool', async ({
  coordinator: c, actorCalled, page,
}) => {
  await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  const ctd = await signedIn(page, c.url);
  const poolId = await ctd.pool('Scaled pool', 1, 5);
  await ctd.openPool(poolId);
  const minimum = page.getByRole('spinbutton', { name: 'Minimum workers' });

  // Nothing is typed yet, so the update replaces the unsaved copy of the pool under the focused field.
  await it.expect(demandLine(page)).toHaveText(counted(0, '1 worker', '1 to 5'));
  await minimum.focus();
  // Note the field's state after every redraw: a later redraw would hide a mark that an earlier one left behind.
  await page.evaluate(() => {
    const marks: (string | null)[] = [];
    Object.assign(window, { marks });
    new MutationObserver(() => marks.push(document.querySelector('[name=minWorkers]')!.getAttribute('aria-invalid')))
      .observe(document.getElementById('app')!, { childList: true });
  });
  // The new minimum is above the old maximum, but not above the new one.
  await ctd.rename(poolId, 'Renamed elsewhere', { minWorkers: 10, maxWorkers: 20 });
  await it.expect(page.getByLabel('Display name')).toHaveValue('Renamed elsewhere');
  await it.expect(minimum).toBeFocused();
  await it.expect(minimum).toHaveValue('10');
  const marks = await page.evaluate(() => (window as unknown as { marks: (string | null)[] }).marks);
  it.expect(marks.length).toBeGreaterThan(0);
  it.expect(marks).not.toContain('true');
  await it.expect(minimum).toHaveAttribute('aria-describedby', 'pool-limits-help');
  await minimum.fill('30');
  await page.getByRole('button', { name: 'Save', exact: true }).focus();
  await page.getByRole('button', { name: 'Save', exact: true }).press('Enter');
  await it.expect(page.getByRole('alert')).toHaveText('The minimum cannot be above the maximum.');

  // The error stays with the field, and goes when the value is corrected.
  await redrawByLiveUpdate(page, ctd.pool, 'With error');
  await it.expect(minimum).toBeFocused();
  await it.expect(minimum).toHaveAttribute('aria-invalid', 'true');
  await minimum.fill('3');
  await it.expect(minimum).not.toHaveAttribute('aria-invalid', 'true');
  const sent = page.waitForRequest(request => request.method() === 'PUT');
  await minimum.press('Enter');
  it.expect((await sent).postDataJSON()).toMatchObject({ displayName: 'Renamed elsewhere', minWorkers: 3 });
});

it.describe('with a worker provider', () => {
  it.use({ workerProvisioning: true });

  it('saving an on-demand pool sends no limit fields', async ({ coordinator: c, actorCalled, page }) => {
    await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'pools'));
    await startPool(page, 'Hosted pool');
    await page.getByRole('radio', { name: /On demand/ }).check();
    await page.getByRole('button', { name: /Continue to provider/ }).click();
    await page.getByRole('combobox', { name: 'Provider', exact: true }).selectOption('fake');
    await page.getByRole('spinbutton', { name: 'Maximum concurrent workers', exact: true }).fill('3');
    await page.getByRole('button', { name: 'Create pool', exact: true }).click();
    await page.getByRole('row').filter({ hasText: 'Hosted pool' }).getByRole('button', { name: 'Manage' }).click();

    await page.getByLabel('Display name').fill('Hosted pool renamed');
    const sent = page.waitForRequest(request => request.method() === 'PUT');
    await page.getByRole('button', { name: 'Save', exact: true }).click();
    const body = (await sent).postDataJSON();
    it.expect(body.displayName).toBe('Hosted pool renamed');
    it.expect(Object.keys(body)).not.toContain('minWorkers');
    it.expect(Object.keys(body)).not.toContain('maxWorkers');
    await it.expect(demandLine(page)).toHaveCount(0);
  });

  it('a live update leaves the cursor in a provisioning number field', async ({ coordinator: c, actorCalled, page }) => {
    await actorCalled(administrator).attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
    const ctd = await signedIn(page, c.url);
    await ctd.openPool(await ctd.pool('Scaled pool', 1, 20));
    await page.getByRole('button', { name: 'All Worker Pools' }).click();
    await startPool(page, 'Hosted pool');
    await page.getByRole('radio', { name: /On demand/ }).check();
    await page.getByRole('button', { name: /Continue to provider/ }).click();
    await page.getByRole('combobox', { name: 'Provider', exact: true }).selectOption('fake');

    for (const label of ['Maximum concurrent workers', 'Registration timeout (minutes)']) {
      const field = page.getByRole('spinbutton', { name: label, exact: true });
      await field.fill('');
      await field.pressSequentially('1');
      await redrawByLiveUpdate(page, ctd.pool, label + ' end');
      await field.pressSequentially('5');
      await it.expect(field).toHaveValue('15');

      await field.press('ArrowLeft');
      await redrawByLiveUpdate(page, ctd.pool, label + ' middle');
      await field.pressSequentially('0');
      await it.expect(field).toHaveValue('105');
    }
  });
});
