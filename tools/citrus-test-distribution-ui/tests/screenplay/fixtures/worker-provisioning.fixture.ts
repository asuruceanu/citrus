import { mkdir, writeFile } from 'node:fs/promises';
import path from 'node:path';
import type { Page } from '@playwright/test';

export async function installTestProvisioner(directory: string) {
  const services = path.join(directory,'META-INF/services');
  await mkdir(services,{recursive:true});
  await writeFile(path.join(services,'org.citrusframework.distribution.provisioning.WorkerProvisioner'),
    'org.citrusframework.distribution.coordinator.FakeWorkerProvisioner\n');
}

export async function serveRetryOrigins(page: Page, git: { gitBranch?: string, gitCommit?: string } = {}) {
  const at = Date.now() - 3000;
  const session = {...git, sessionId:'sess-origin', projectName:'Origin fixture', status:'PASSED', startedAt:at,
    finishedAt:at+2000, submissionOrigin:'local', modules:['tests'], totalTests:1, passedTests:1};
  const workers = [{workerId:'shared-worker', origin:'github-actions', state:'IDLE', poolId:'pool', capabilities:{}, registeredAt:at},
    {workerId:'old-worker', state:'OFFLINE', poolId:'pool', capabilities:{}, registeredAt:at}];
  const attempt = {sessionId:session.sessionId, partitionId:'part', moduleName:'tests', workerId:'shared-worker',
    estimatedDurationMs:200, requiredCapabilities:{}, workUnits:[], startedAt:at, finishedAt:at+300};
  const partitions = [{...attempt, attempt:0, state:'LOST', workerOrigin:'local'},
    {...attempt, attempt:1, state:'COMPLETED', workerOrigin:'github-actions', startedAt:at+500, finishedAt:at+1000}];
  await page.route('**/api/v1/sessions?*', r => r.fulfill({json:[session,
    {...session,sessionId:'shard-one',runGroup:'mixed-build',submissionOrigin:'github-actions'},
    {...session,sessionId:'shard-two',runGroup:'mixed-build'}]}));
  await page.route('**/api/v1/sessions/*/maven-submission', r => r.fulfill({json:
    r.request().url().includes('/shard-one/') ? {projects:'core/citrus-base',noTransferProgress:true,properties:{
      'citrus.test.distribution.partitionPolicy':'LPT','custom.password':'[hidden]'}} : r.request().url().includes('/shard-two/') ?
      {workSubmissionId:'first-remote-work',properties:{skipITs:'true','private.setting':'[hidden]'}} : null}));
  await page.route('**/api/v1/workers', r => r.fulfill({json:workers}));
  await page.route('**/api/v1/sessions/sess-origin', r => r.fulfill({json:{session, partitions, tests:[], workspaceChanges:[]}}));
}
