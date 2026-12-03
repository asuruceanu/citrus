import { rmSync } from 'node:fs';
import type { Reporter, TestCase, TestResult } from '@playwright/test/reporter';

/** Playwright's automatic failure snapshot can include a one-time credential still visible in the page. */
export default class DiagnosticsReporter implements Reporter {
  onTestEnd(_test: TestCase, result: TestResult) {
    for (const attachment of [...result.attachments]) {
      if (attachment.name !== 'error-context') continue;
      if (attachment.path) rmSync(attachment.path, {force:true});
      result.attachments.splice(result.attachments.indexOf(attachment),1);
    }
  }
}
