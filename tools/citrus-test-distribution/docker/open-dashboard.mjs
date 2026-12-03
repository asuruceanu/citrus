// Copyright the original author or authors.
// Licensed under the Apache License, Version 2.0.

import { createHash, X509Certificate } from 'node:crypto';
import { readFileSync } from 'node:fs';
import { createRequire } from 'node:module';

// Use the same pinned browser dependency as the CTD dashboard tests.
const require = createRequire(new URL('../../citrus-test-distribution-ui/package.json', import.meta.url));

async function openDashboard() {
  const [address, certificate, mode] = process.argv.slice(2);
  const origin = new URL(address);
  if (origin.protocol !== 'https:' || !['localhost', '127.0.0.1', '[::1]'].includes(origin.hostname)
      || origin.href !== origin.origin + '/') throw Error('Expected a local HTTPS dashboard origin.');

  const login = JSON.parse(readFileSync(0, 'utf8'));
  const { chromium } = require('playwright');
  const publicKey = new X509Certificate(readFileSync(certificate)).publicKey.export({ type: 'spki', format: 'der' });
  const pin = createHash('sha256').update(publicKey).digest('base64');
  const headless = mode === '--headless';
  const browser = await chromium.launch({ headless, args: ['--ignore-certificate-errors-spki-list=' + pin] });
  try {
    const context = await browser.newContext({ viewport: null });
    const signedIn = await context.request.post(origin.origin + '/api/authenticate', {
      form: { username: login.email, password: login.password, rememberMe: 'true' }, maxRedirects: 0,
    });
    if (!signedIn.ok()) throw Error('Sign-in failed. Check the configured local administrator email and password.');
    const response = await context.request.get(origin.origin + '/api/account', { maxRedirects: 0 });
    const account = response.ok() && await response.json();
    if (account.email !== login.email || !account.authorities?.includes('ROLE_ADMIN'))
      throw Error('The configured account is not an active administrator.');
    const page = await context.newPage();
    await page.goto(origin.origin + '/ui/index.html#overview');
    await page.getByRole('heading', { name: 'Test Distribution Control Plane' }).waitFor();
    console.log('Signed in to the local CTD dashboard.');
    if (!headless) await new Promise(resolve => {
      page.once('close', resolve);
      browser.once('disconnected', resolve);
    });
  } finally {
    await browser.close();
  }
}

openDashboard().catch(error => {
  console.error(error.message);
  process.exitCode = 1;
});
