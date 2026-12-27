import { page, identity } from './page.js';
import { html } from '../vendor/htm-mini.js';
import { client } from './client.js';
import { layout, message } from './forms.js';
import * as setup from './setup.js';
import * as login from './login.js';
import * as register from './register.js';
import * as recovery from './recovery.js';
import * as logout from './logout.js';
import * as profile from '../account/profile.js';
import * as password from '../account/change-password.js';
import * as credentials from '../account/api-credentials.js';
import * as users from '../admin/users.js';
import * as provisioners from '../admin/provisioner-credentials.js';
import * as providers from '../admin/providers.js';

import * as provisioningAudit from '../admin/provisioning-audit.js';

const screens = {setup,login,register,recovery,logout,profile,'change-password':password,'api-credentials':credentials,users,providers,provisioners,'provisioning-audit':provisioningAudit};
const publicScreens = new Set(['login','setup','register','recovery','resume']);
export function dashboardPermissions(account) {
  const roles = account?.authorities || [];
  const admin = roles.includes('ROLE_ADMIN');
  return {admin, manage:admin || roles.includes('ROLE_MAINTAINER')};
}
const adminPages = ['users', 'providers', 'provisioners', 'provisioning-audit'];

export function accountMenu(account, path) {
  if (!account) return null;
  const name = [account.firstName, account.lastName].filter(Boolean).join(' ') || account.email;
  function entry(label, route, active, icon) {
    return html`<a href=${'#' + route} aria-label=${label} data-nav-label=${label}
      data-focus-id=${'nav-' + route} aria-current=${active ? 'location' : undefined}
      class=${'nav-btn' + (active ? ' active' : '')}>
      <span class="nav-btn-left"><svg class="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true"><path d=${icon}/></svg>
      <span class="nav-label">${label}</span></span></a>`;
  }
  return html`<nav class="account-menu" aria-label="Account navigation">
    ${dashboardPermissions(account).admin ? entry('Administration','users',adminPages.includes(path),
      'M12 3l8 3v5c0 5-4 8-8 10-4-2-8-5-8-10V6z M9 12l2 2 4-4') : null}
    ${entry('Account','profile',['profile','change-password','api-credentials','logout'].includes(path),
      'M16 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0 M4 21v-2a6 6 0 0 1 6-6h4a6 6 0 0 1 6 6v2')}
    <a class="nav-btn" href="help/index.html" target="_blank" rel="noopener"
       aria-label="Help (opens in a new tab)" data-nav-label="Help" data-focus-id="nav-help">
      <span class="nav-btn-left"><svg class="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M12 5.5C9.2 4 6 3.8 3 4.5v14c3-.7 6.2-.5 9 1 2.8-1.5 6-1.7 9-1v-14c-3-.7-6.2-.5-9 1Zm0 0v14"/>
      </svg><span class="nav-label">Help</span></span>
    </a>
    <div class="sidebar-identity" title=${name}><span class="sidebar-avatar" aria-hidden="true">${identity(account).initials}</span><div><strong>${name}</strong><small>${identity(account).role}</small></div></div></nav>`;
}

function settingsNavigation(account, path) {
  const administrative = adminPages.includes(path);
  if (administrative && !dashboardPermissions(account).admin) return null;
  const links = administrative
    ? [['users','Users'], ['providers','Authentication Providers'], ['provisioners','Pool credentials'], ['provisioning-audit','Provisioning audit log']]
    : [['profile','Profile'], ...(account.canChangePassword ? [['change-password','Change password']] : []),
       ['api-credentials','API credentials'], ['logout','Sign out']];
  return html`<nav class="section-nav" aria-label=${administrative ? 'Administration pages' : 'Account pages'}>
    ${links.map(([route,label]) => html`<a href=${'#'+route} aria-current=${route === path ? 'page' : undefined}>${label}</a>`)}
    </nav>`;
}

export function startNavigation(startDashboard, stopDashboard, settingsShell, publicHeader) {
  const root = document.getElementById('app');
  let resume = null;
  let lastAccountPage = 'profile';
  let setupDone = false;
  let ready = false;
  let serial = 0;
  const api = client.request.bind(client);
  const navigate = hash => { if (location.hash !== '#'+hash) location.hash = hash; else route(); };
  const replace = hash => history.replaceState(null,'','#'+hash);
  const destination = () => (sessionStorage.getItem('ctd.return') || '#overview').slice(1);
  function signedIn() {
    const next = destination();
    sessionStorage.removeItem('ctd.return');
    replace(next); location.reload();
  }
  function signedOut() {
    sessionStorage.removeItem('ctd.return');
    replace('login'); location.reload();
  }
  async function route() {
    if (!ready) return;
    const version = ++serial;
    try { await renderRoute(version); } catch (error) { if (version === serial) fail(error); }
  }
  async function renderRoute(version) {
    let path = location.hash.replace(/^#\/?/,'').split('?')[0] || 'overview';
    if (!setupDone && path !== 'setup') setupDone = await api('/api/setup/status');
    if (version !== serial) return;
    if (!setupDone) path = 'setup';
    else if (!client.account && (!publicScreens.has(path) || path === 'setup')) {
      if (!publicScreens.has(path)) sessionStorage.setItem('ctd.return',location.hash || '#overview');
      path = resume?.available ? 'resume' : 'login';
    } else if (client.account && publicScreens.has(path)) path = 'overview';
    if (!screens[path] && path !== 'resume') {
      if (publicScreens.has(location.hash.slice(1))) replace(path);
      startDashboard(); return;
    }
    stopDashboard();
    const info = await api('/api/auth/info');
    if (version !== serial) return;
    if (path === 'register' && !info.registration.enabled) path = 'login';
    if (path === 'resume' && !resume?.available) path = 'login';
    const githubFailure = path === 'login' && location.hash.includes('error=github');
    if (location.hash.replace(/^#\/?/,'').split('?')[0] !== path) replace(path);
    const panel = html`<main class="account-main"></main>`;
    if (client.account) {
      panel.settingsNav = settingsNavigation(client.account, path);
      root.replaceChildren(settingsShell(path, panel));
    } else {
      root.replaceChildren(html`<div class="account-shell" data-public="yes">${publicHeader()}${panel}</div>`);
    }
    if (adminPages.includes(path) && !client.account.authorities.includes('ROLE_ADMIN')) {
      layout(panel,'Access denied',html`<a href="#overview">Return to dashboard</a>`); return;
    }
    if (path === 'resume') {
      const find = page(panel,'resume');
      find('#resume').onclick = async event => {
        event.currentTarget.disabled = true;
        const resumeOnce = async () => {
          try { await api('/api/account'); }
          catch (error) {
            if (error.status !== 401) throw error;
            const fresh = await api('/api/session/resume');
            if (!fresh?.available || !fresh.resumeToken) throw error;
            await api('/api/session/resume','POST',undefined,{'X-Resume-Token':fresh.resumeToken});
          }
        };
        try {
          if (navigator.locks) await navigator.locks.request('ctd-session-resume', resumeOnce);
          else await resumeOnce();
          signedIn();
        }
        catch { resume = null; navigate('login'); }
      };
      return;
    }
    if (['profile','change-password','api-credentials'].includes(path)) lastAccountPage=path;
    try {
      await screens[path].mount(panel,{info,account:client.account,githubFailure,lastAccountPage,api,navigate,signedIn,signedOut,
        refreshIdentity:async () => {
          const current = await client.refreshIdentity();
          if (serial === version) root.querySelector('.account-menu')?.replaceWith(accountMenu(current,path));
          return current;
        }});
    } catch (error) { if (version !== serial) return; layout(panel,'Could not load this page',html`<button class="btn" onClick=${route}>Retry</button>`);message(panel,error.message); }
  }
  async function expired() {
    stopDashboard();
    ++serial;
    root.replaceChildren();
    if (!publicScreens.has(location.hash.slice(1))) sessionStorage.setItem('ctd.return',location.hash || '#overview');
    resume = await api('/api/session/resume').catch(()=>null);
    navigate(resume?.available ? 'resume' : 'login');
  }
  client.onExpiry = expired;
  client.onPermissionsChanged = () => route().catch(fail);
  window.addEventListener('pagehide', () => {
    stopDashboard();
    root.replaceChildren();
  });
  window.addEventListener('pageshow', event => { if (event.persisted) location.reload(); });
  window.addEventListener('hashchange',()=>{if (ready) route().catch(fail);});
  function fail(error) {
    stopDashboard();
    layout(root,'Coordinator unavailable',html`<div><p>${error.message}</p><button class="btn" onClick=${()=>location.reload()}>Retry</button></div>`);
  }
  for (const type of ['click','input','keydown']) {
    root.addEventListener(type,()=>{ if (location.hash !== '#logout') client.activity().catch(()=>{}); },true);
  }
  return (async () => {
    setupDone = await api('/api/setup/status');
    if (setupDone) {
      try { await client.refreshIdentity(); }
      catch (error) { if (error.status !== 401) throw error; resume = await api('/api/session/resume'); }
    }
    ready = true; await route();
  })().catch(fail);
}
