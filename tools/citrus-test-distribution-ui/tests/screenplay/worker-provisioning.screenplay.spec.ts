import { serveRetryOrigins } from './fixtures/worker-provisioning.fixture';
import { it } from './fixtures/coordinator.fixture';
import { administrator } from './actors';
import { open, setup, signIn } from './tasks/accounts';

it('shows each recorded origin across the overview, workers and retried waterfall attempts', async ({coordinator:c,actorCalled,page}) => {
  await serveRetryOrigins(page);
  const actor = actorCalled(administrator);
  await actor.attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'overview'));
  await it.expect(page.locator('[aria-label^="Maven submission · Local"]').first()).toBeVisible();
  await it.expect(page.locator('[aria-label^="Workers · Origin incomplete"]')).toHaveAttribute('title', /Unknown 1/);
  await actor.attemptsTo(open(c.url,'workers'));
  const worker = page.getByRole('button',{name:'Details for shared-worker · Worker origin · GitHub Actions'});
  await worker.focus();
  await worker.press('Enter');
  await it.expect(worker).toHaveAttribute('aria-expanded','true');
  await it.expect(page.getByRole('button',{name:/Details for old-worker .*Unknown/})).toBeVisible();
  await actor.attemptsTo(open(c.url,'session/sess-origin/waterfall'));
  await it.expect(page.locator('.waterfall-worker-label[aria-label*="Local"]').first()).toBeVisible();
  await it.expect(page.locator('.waterfall-worker-label[aria-label*="GitHub Actions"]').first()).toBeVisible();
  await it.expect(page.locator('[aria-label^="Assignment origin · GitHub Actions"]').first()).toBeVisible();
});

it.use({workerProvisioning:true});
it('creates a pool on demand, preserves the draft across Back and checks both installed providers', async ({coordinator:c,actorCalled,page}) => {
  await page.setViewportSize({width:1280,height:1000});
  await actorCalled(administrator).attemptsTo(setup(c.url,c.admin),signIn(c.url,c.admin),open(c.url,'pools'));
  await page.getByRole('button',{name:'Create Pool'}).click();
  await page.getByLabel('Display name').fill('Integration workers');
  await page.getByLabel('Worker provisioning').selectOption('on-demand');
  await page.getByRole('button',{name:'Next',exact:true}).click();
  await page.getByLabel('Provider',{exact:false}).filter({visible:true}).first().selectOption('github-actions');
  await it.expect(page.getByLabel('Credential reference')).toBeVisible();
  const repository = page.getByLabel('Repository', {exact:false}).first();
  await repository.fill('citrus-project/worker-workflows');
  await repository.press('Tab');
  await it.expect(page.locator('input[name="workflow"]')).toBeFocused();
  await page.getByLabel('Credential reference').fill('ci-workers');
  if (process.env.CTD_POOL_SCREENSHOT) {
    const card = page.getByRole('heading',{name:'Worker provisioning'}).locator('..').locator('..');
    await card.scrollIntoViewIfNeeded();
    const clip = await card.boundingBox();
    if (!clip) throw new Error('Provisioning card has no visible bounds');
    await page.screenshot({path:process.env.CTD_POOL_SCREENSHOT, clip});
  }
  await page.getByRole('button',{name:'Check configuration'}).click();
  const evidence = page.getByRole('list', {name:'Configuration checks'});
  await it.expect(evidence.getByText('Credential reference · Unverified')).toBeVisible();
  await it.expect(evidence.getByText('Workflow access · Skipped')).toBeVisible();
  await it.expect(page.locator('input[name="credentialRef"]')).toHaveAttribute('aria-invalid','true');
  await it.expect(repository).toHaveValue('citrus-project/worker-workflows');
  await page.getByRole('button',{name:'Back',exact:true}).click();
  await it.expect(page.getByLabel('Display name')).toHaveValue('Integration workers');
  await page.getByRole('button',{name:'Next',exact:true}).click();
  await page.getByLabel('Provider',{exact:false}).filter({visible:true}).first().selectOption('fake');
  await page.getByRole('button',{name:'Check configuration'}).click();
  await it.expect(page.getByText('Configuration verified.')).toBeVisible();
  await page.getByRole('button',{name:'Save',exact:true}).click();
  const row = page.getByRole('row').filter({hasText:'Integration workers'});
  await it.expect(row).toBeVisible();
  await row.getByRole('button',{name:'Manage'}).click();
  await it.expect(page.getByLabel('Maximum concurrent workers')).toHaveValue('1');
});
