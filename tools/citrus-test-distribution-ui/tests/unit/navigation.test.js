import { jest } from '@jest/globals';

test('the workers dashboard opens directly from its hash', async () => {
  history.replaceState(null, '', '#workers');
  global.fetch = jest.fn(async path => {
    const results = {'/api/setup/status':true, '/api/account':{email:'a@example.org',authorities:['ROLE_MEMBER']},
      '/api/auth/info':{github:{enabled:false},registration:{enabled:true}}};
    if (!(path in results)) return new Promise(() => {});
    return {ok:true,status:200,text:async()=>JSON.stringify(results[path])};
  });
  global.EventSource = class { addEventListener() {} close() {} };
  await import('../../src/main/resources/META-INF/resources/dist-ui/app.js');
  await jest.advanceTimersByTimeAsync(0);
  expect(document.documentElement.dataset.theme).toBe('dark');
  expect(document.querySelector('.sidebar-footer a[href="#profile"]')?.getAttribute('aria-label')).toBe('Account');
  expect(document.querySelector('.sidebar-footer a[href="#users"]')).toBeNull();
  const help = document.querySelector('.sidebar-footer a[href="help/index.html"]');
  expect(help?.getAttribute('data-nav-label')).toBe('Help');
  expect(help?.target).toBe('_blank');
  expect(document.querySelector('.sidebar-footer-text')?.textContent).toBe('Powered by Citrus™');
  expect(document.querySelector('.topbar .account-menu')).toBeNull();
  expect(document.querySelector('main')?.textContent).toMatch(/workers/i);
  const dialog = document.createElement('dialog');
  dialog.className = 'record-delete-dialog';
  dialog.close = jest.fn();
  document.body.append(dialog);
  window.dispatchEvent(new Event('pagehide'));
  expect(dialog.close).toHaveBeenCalled();
  expect(dialog.isConnected).toBe(false);
});

test('dashboard controls follow the signed-in role', async () => {
  const { dashboardPermissions } = await import('../../src/main/resources/META-INF/resources/dist-ui/auth/navigation.js');
  expect(dashboardPermissions({authorities:['ROLE_MEMBER']})).toEqual({manage:false,admin:false});
  expect(dashboardPermissions({authorities:['ROLE_MAINTAINER']})).toEqual({manage:true,admin:false});
  expect(dashboardPermissions({authorities:['ROLE_ADMIN']})).toEqual({manage:true,admin:true});
});

test('account navigation identifies the signed-in user by their saved name or email', async () => {
  const { accountMenu } = await import('../../src/main/resources/META-INF/resources/dist-ui/auth/navigation.js');
  const account = {email:'team@example.org',authorities:['ROLE_MEMBER']};
  expect(accountMenu(account).textContent).toContain(account.email);
  expect(accountMenu({...account,firstName:'Carla',lastName:'Lane'}).textContent).toContain('Carla Lane');
});

test.each([
  ['#users', false, null, 'Welcome to Citrus Test Distribution'],
  ['#register', true, null, 'Sign in to your dashboard'],
  ['#users', true, {email:'member@example.org',authorities:['ROLE_MEMBER']}, 'Access denied'],
])('direct navigation to %s checks setup and role before starting dashboard traffic', async (hash,setup,account,title) => {
  await jest.isolateModulesAsync(async () => {
    const { client } = await import('../../src/main/resources/META-INF/resources/dist-ui/auth/client.js');
    const { startNavigation } = await import('../../src/main/resources/META-INF/resources/dist-ui/auth/navigation.js');
    history.replaceState(null,'',hash);
    client.request = jest.fn(async path => {
      if (path === '/api/setup/status') return setup;
      if (path === '/api/account') {
        if (!account) throw Object.assign(new Error('Signed out'),{status:401});
        return account;
      }
      if (path === '/api/session/resume') return {available:false};
      if (path === '/api/auth/info') return {registration:{enabled:false},github:{enabled:false}};
      throw new Error('Unexpected request');
    });
    const start = jest.fn(), stop = jest.fn();
    await startNavigation(start,stop,(_path,panel)=>panel,()=>document.createElement('header'));
    expect(document.querySelector('h1').textContent).toBe(title);
    expect(start).not.toHaveBeenCalled();
    expect(stop).toHaveBeenCalled();
    expect(document.querySelector('a[href="#register"]')).toBeNull();
  });
});
