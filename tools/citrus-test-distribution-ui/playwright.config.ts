import { defineConfig } from '@playwright/test';
export default defineConfig({
  testDir: './tests/screenplay', testMatch: '**/*.screenplay.spec.ts', timeout: 60000,
  fullyParallel: true, workers: 2, retries: process.env.CI ? 1 : 0,
  outputDir: 'target/playwright-results', reporter: [['./tests/screenplay/fixtures/diagnostics-reporter.ts'], ['list'], ['@serenity-js/playwright-test', { crew: [] }]],
  use: { browserName: 'chromium', trace: 'off', screenshot: 'off', video: 'off' },
});
