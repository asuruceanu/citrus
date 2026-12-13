import { Interaction } from '@serenity-js/core';
import type { Locator } from '@playwright/test';
import { Enter, Key, Press } from '@serenity-js/web';
import { administrator } from './actors';
import { it } from './fixtures/coordinator.fixture';
import { open, setup, signIn } from './tasks/accounts';
import { field } from './ui/account';

it('Historical Usage explains invalid capability filters on blur and accepts a correction', async ({
  coordinator: c, actorCalled, page,
}) => {
  const actor = actorCalled(administrator);
  const capability = field('capabilities');
  await actor.attemptsTo(
    setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'usage'),
    Enter.theValue('jdk==21').into(capability), Press.the(Key.Tab).in(capability),
  );
  const input = page.getByRole('textbox', { name: 'Filter by capability or requirement' });
  await it.expect(input).toHaveAttribute('aria-invalid', 'true');
  await it.expect(input).toHaveAccessibleDescription(/key=value/);

  await actor.attemptsTo(Enter.theValue('jdk=21').into(capability));
  await it.expect(input).not.toHaveAttribute('aria-invalid', 'true');
  const request = page.waitForRequest(request => new URL(request.url()).searchParams.get('filter') === 'jdk=21');
  await actor.attemptsTo(Press.the(Key.Enter).in(capability));
  await request;
  await it.expect(page.getByRole('button', { name: 'Remove jdk=21' })).toBeVisible();
  await it.expect(input).toHaveValue('');
});

it('Test History distinguishes a failed load from an empty result and supports retry', async ({
  coordinator: c, actorCalled, page,
}) => {
  const actor = actorCalled(administrator);
  const history = '**/api/v1/tests/history?*';
  await page.route(history, route => route.fulfill({ status: 503, body: 'Unavailable' }));
  await actor.attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'history'));
  const retry = page.getByRole('button', { name: 'Retry loading test history' });
  const empty = page.getByText('No test records match these filters.');
  await it.expect(retry).toBeVisible();
  await it.expect(empty).toHaveCount(0);

  await page.unroute(history);
  // Dashboard refreshes can replace the button while the browser is preparing the click.
  await actor.attemptsTo(Interaction.where('#actor retries loading test history', () => retry.click()));
  await it.expect(empty).toBeVisible();
  await it.expect(retry).toHaveCount(0);
});

// Background refresh can replace a filter button between focus and the key press.
const activateFilter = (control: Locator) =>
  Interaction.where('#actor selects the filter with Enter', () => control.press('Enter'));

it('selecting dashboard filters keeps keyboard focus on the selected control', async ({
  coordinator: c, actorCalled, page,
}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin));
  for (const [route, label] of [['sessions', 'RUNNING'], ['workers', 'IDLE'], ['history', 'Last attempt failed']]) {
    const filter = page.getByRole('button', { name: new RegExp('^' + label) });
    await actor.attemptsTo(open(c.url, route), activateFilter(filter));
    await it.expect(filter).toHaveAttribute('aria-pressed', 'true');
    await it.expect(filter).toBeFocused();
  }
});

it('keeps the open sort menu usable when test history arrives', async ({coordinator: c, actorCalled, page}) => {
  const actor = actorCalled(administrator);
  await actor.attemptsTo(setup(c.url, c.admin), signIn(c.url, c.admin), open(c.url, 'history'));
  await it.expect(page.getByText('No test records match these filters.')).toBeVisible();
  let releaseHistory!: () => void;
  const waiting = new Promise<void>(resolve => { releaseHistory = resolve; });
  const history = '**/api/v1/tests/history?*';
  await page.route(history, async route => {
    await waiting;
    await route.fulfill({ json: [] });
  });

  const request = page.waitForRequest(history);
  await page.getByRole('button', { name: 'Test History & Flakiness' }).click();
  await request;
  const sort = page.getByRole('combobox', { name: 'Sort tests' });
  const response = page.waitForResponse(history);
  try {
    await sort.click();
  } finally {
    releaseHistory();
  }
  await (await response).finished();
  await page.getByRole('option', { name: 'Slowest first' }).click({ timeout: 5000 });
  await it.expect(sort).toHaveValue('duration');
});
