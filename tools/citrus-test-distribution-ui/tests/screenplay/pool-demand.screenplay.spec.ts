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
