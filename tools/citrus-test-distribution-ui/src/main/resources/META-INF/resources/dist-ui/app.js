import { validateFields } from './auth/validation.js';
import { dashboardTheme, STORAGE_THEME_KEY } from './theme.js';
import { citrusLogoSvg, brandWords } from './brand.js';
/*
 * Copyright the original author or authors.
 * Licensed under the Apache License, Version 2.0.
 *
 * Citrus Test Distribution Dashboard — Zero-Node ESM SPA (htm-mini).
 */

import { client } from './auth/client.js';
import { startNavigation, accountMenu, dashboardPermissions } from './auth/navigation.js';
import { renderPartitionTiming } from './partition-timing.js';
import { sessionTiming } from './session-timing.js';
import { html } from './vendor/htm-mini.js';
import { openPicker } from './search-picker.js';
import { submissionButton } from './maven-submission.js';
import { draftBinding, editor as provisioningEditor, fieldError } from './provisioning/settings.js';
import { originLabel, originIcon, originIndicator, originHint, showHint } from './provisioning/origins.js';
import { renderUsageChart } from './usage-chart.js';
import { countedResults, runLabel, testIdentity } from './test-results.js';

const STORAGE_LOG_WRAP_KEY = 'citrus.dist.logWrap';
const POLL_INTERVAL_MS = 4000;
const AGENT_POOLS_API = '/api/v1/agent-pools';
const USAGE_INTERVAL_HEADER = 'X-Citrus-Usage-Sample-Interval-Ms';
const DEFAULT_USAGE_REFRESH_INTERVAL_MS = 15_000;
const MAX_TIMEOUT_MS = 2 ** 31 - 1;
// Full session detail can be several MB for large suites: reload it at most this often during live updates.
const DETAIL_MIN_INTERVAL_MS = 2000;
const VALID_DETAIL_TABS = new Set(['waterfall', 'tests', 'failures', 'files']);
// Workers and builds use these to agree on supported features; nobody has to read or set them.
function isInternalCapability(key) {
  return key === 'citrus-worker' || key.startsWith('citrus.workspace.');
}

function visibleCapabilities(capabilities) {
  return Object.entries(capabilities || {}).filter(([key]) => !isInternalCapability(key));
}

const state = {
  view: 'overview', // 'overview' | 'sessions' | 'session-detail' | 'workers' | 'history' | 'pools' | 'usage'
  detailTab: 'waterfall', // 'waterfall' | 'tests' | 'failures' | 'files'
  sidebarCollapsed: false,
  mobileMenuOpen: false,
  theme: dashboardTheme(),
  authError: '',
  sseConnected: false,
  toastMessage: '',

  sessions: [],
  selectedSessionId: null,
  sessionDetail: null,
  sessionDetailError: null,
  workers: [],
  history: [],
  historyLoaded: false,
  historyError: false,
  pools: null,
  poolListError: '',
  selectedPoolId: null,
  poolDetail: null,
  poolDetailError: '',
  poolDraft: null,
  poolDemand: null,
  providerCatalogue: [],
  provisioning: null,
  poolKeyDescription: '',
  poolKeyTouched: new Set(),
  poolMutationError: '',
  poolMutationInFlight: false,
  poolSecret: null,
  draggedPoolId: null,
  usageWindow: '1h',
  usageFilter: { chips: {}, input: '', touched: new Set() },
  usage: null,
  usageError: '',
  usageSelections: new Map(),

  // Filters
  sessionQuery: '',
  expandedRunGroups: new Set(),
  sessionStatusFilter: 'ALL',
  testQuery: '',
  testStatusFilter: 'ALL',
  localTestsSession: null,
  workerQuery: '',
  workerStateFilter: 'CONNECTED',
  expandedWorkers: new Set(),
  historyQuery: '',
  historyOutcome: 'all',
  historyProject: '',
  historySort: 'attention',
  historyRunDetails: null,

  // Modals
  selectedPartition: null,
  waterfallExpanded: false,
  showIdleGaps: true,
  showOtherShards: false,
  pages: {}, // current page per paginated table
  pageContexts: {}, // session and filters each table's current page belongs to
  selectedTestExecution: null,
  testExecutionTab: 'failure', // 'failure' | 'logs', only for failed tests
  linkedTestExecution: null, // { sessionId, executionId, tab } from a shared link until its session has loaded
  testLogSummaries: null, // { sessionId, captured: Set<executionId> }
  logFilter: 'ALL', // 'ALL' | 'OUT' | 'ERR'
  logQuery: '',
  logMatchIndex: 0,
  logWrap: localStorage.getItem(STORAGE_LOG_WRAP_KEY) === 'true',
  expandedWorkspaceChange: null
};

document.documentElement.setAttribute('data-theme', state.theme);

const permissions = () => dashboardPermissions(client.account);
let dashboardActive = false;
let eventSource = null;
let toastTimer = null;
let refreshTimer = null;
let refreshInFlight = false;
let overviewRefreshing = false;
let refreshPending = false;
let activityPending = false;
let lastDetailLoadAt = 0;
let detailTimer = null;
// A new request or leaving the detail view invalidates earlier responses.
let detailRequestSeq = 0;
let detailRequestInFlight = null;
let workerRequestSeq = 0;
let poolDataRevision = 0;
let poolRefreshInFlight = false;
let poolRefreshPending = false;
let poolViewSeq = 0;
let poolRefreshTimer = null;
let demandTimer = null;
// The demand read under way; leaving the pool aborts it.
let demandRequest = null;
let demandPending = false;
let lastDemandReadAt = 0;
// Each demand read takes the coordinator lock, and busy builds send many events.
const DEMAND_MIN_INTERVAL_MS = 1000;
const DEMAND_TIMEOUT_MS = 10000;
let usageRefreshTimer = null;
let usageRequest = null;
let usageRefreshIntervalMs = DEFAULT_USAGE_REFRESH_INTERVAL_MS;
let workerPollInFlight = false;
let pollTimer = null;
let suppressHashChange = false;
// Saved test output per execution id while the test window stays open: { status, data, lines }.
const testLogCache = new Map();
let testLogSummarySeq = 0;
let logMatchCount = 0;
// Applied after the next render: 'bottom' | 'match' scrolls the log, a focus id moves focus.
let pendingLogScroll = null;
let pendingFocusId = null;

function showToast(msg) {
  state.toastMessage = msg;
  renderApp();
  if (toastTimer) clearTimeout(toastTimer);
  toastTimer = setTimeout(() => {
    state.toastMessage = '';
    renderApp();
  }, 3200);
}

function buildHash() {
  if (state.view === 'session-detail' && state.selectedSessionId) {
    const detailHash = `#session/${encodeURIComponent(state.selectedSessionId)}/${state.detailTab || 'waterfall'}`;
    const execution = testExecutionRoute();
    return execution ? `${detailHash}/${execution}` : detailHash;
  }
  if (state.view === 'history' && state.historyOutcome !== 'all') {
    return `#history?outcome=${state.historyOutcome}`;
  }
  if (state.view === 'pools' && state.selectedPoolId) {
    return `#pools/${encodeURIComponent(state.selectedPoolId)}`;
  }
  return `#${state.view || 'overview'}`;
}

// '<executionId>' opens a test on its Failure tab, '<executionId>/logs' on its Logs tab.
function testExecutionRoute() {
  const link = state.linkedTestExecution;
  if (link?.sessionId === state.selectedSessionId) {
    return `${encodeURIComponent(link.executionId)}${link.tab === 'logs' ? '/logs' : ''}`;
  }
  const t = state.selectedTestExecution;
  if (!t?.id) return '';
  return `${encodeURIComponent(t.id)}${t.status === 'FAILED' && state.testExecutionTab === 'logs' ? '/logs' : ''}`;
}

// The session and tab part of a hash, without an open test window.
function detailRouteOf(hash) {
  return hash.split('/').slice(0, 3).join('/');
}

function syncHash() {
  const target = buildHash();
  if (window.location.hash !== target) {
    suppressHashChange = true;
    window.history.replaceState(null, '', target);
    suppressHashChange = false;
  }
}

function safeDecodeSegment(val) {
  if (!val) return null;
  try {
    return decodeURIComponent(val);
  } catch (_) {
    return val;
  }
}

function applyHashFromLocation() {
  const raw = (window.location.hash || '').replace(/^#/, '').trim();
  if (!raw) return false;
  if (raw.startsWith('session/')) {
    const parts = raw.split('/');
    const sid = safeDecodeSegment(parts[1]);
    const tab = parts[2] && VALID_DETAIL_TABS.has(parts[2]) ? parts[2] : 'waterfall';
    if (sid) {
      const executionId = safeDecodeSegment(parts[3]);
      const executionTab = parts[4] === 'logs' ? 'logs' : 'failure';
      if (executionId && state.selectedTestExecution?.id === executionId && state.selectedSessionId === sid) {
        state.linkedTestExecution = null;
        const tab = state.selectedTestExecution.status === 'FAILED' ? executionTab : 'failure';
        if (state.testExecutionTab !== tab) selectTestExecutionTab(tab, false);
      } else {
        resetTestExecution();
        state.linkedTestExecution = executionId ? { sessionId: sid, executionId, tab: executionTab } : null;
      }
      state.selectedSessionId = sid;
      state.detailTab = tab;
      changeView('session-detail');
      resolveLinkedTestExecution();
      return true;
    }
  }
  resetTestExecution();
  state.linkedTestExecution = null;
  const [view, query] = raw.split('?', 2);
  if (view === 'history') {
    const outcome = new URLSearchParams(query).get('outcome');
    state.historyOutcome = ['failed', 'flaky'].includes(outcome) ? outcome : 'all';
    state.historyProject = '';
    state.historyQuery = '';
    state.historyRunDetails = null;
    changeView('history');
    return true;
  }
  if (raw.startsWith('pools/')) {
    changeView('pools', safeDecodeSegment(raw.slice('pools/'.length)));
    return true;
  }
  if (['overview', 'sessions', 'session-detail', 'workers', 'pools', 'usage'].includes(raw)) {
    changeView(raw);
    return true;
  }
  return false;
}

function changeView(view, poolId = null) {
  if (view === state.view && poolId === state.selectedPoolId) return;
  if (state.view === 'usage') stopUsageRefresh();
  if (state.view === 'session-detail') {
    detailRequestSeq++;
    detailRequestInFlight = null;
    clearTimeout(detailTimer);
    detailTimer = null;
  }
  if (state.view === 'pools' || view === 'pools') {
    poolViewSeq++;
    stopDemandRefresh();
    state.selectedPoolId = poolId;
    state.provisioning = null;
    state.poolDetail = null;
    state.poolDetailError = '';
    state.poolDemand = null;
    state.poolDraft = null;
    state.poolKeyDescription = '';
    state.poolKeyTouched.clear();
    state.poolMutationError = '';
    state.poolSecret = null;
    state.draggedPoolId = null;
  }
  state.view = view;
}

function refreshCurrentView() {
  if (['sessions', 'overview'].includes(state.view) && activityPending) scheduleRefresh();
  loadPools();
  if (state.view === 'usage') loadUsage(true);
}

function setView(view, detailTab = null, poolId = null) {
  state.waterfallExpanded = false;
  changeView(view, poolId);
  if (detailTab && VALID_DETAIL_TABS.has(detailTab)) {
    state.detailTab = detailTab;
  }
  state.mobileMenuOpen = false;
  syncHash();
  refreshCurrentView();
  renderApp();
  if (HISTORY_VIEWS.has(view)) {
    loadHistory(true);
  }
}

function openFlakyHistory() {
  state.historyOutcome = 'flaky';
  state.historyProject = '';
  state.historyQuery = '';
  state.historyRunDetails = null;
  setView('history');
}

function requireApiAccess(response) {
  if (response.status !== 401) return;
  state.authError = 'The dashboard needs authenticated access to the coordinator API.';
  state.poolSecret = null;
  renderApp();
  throw new Error('Unauthorized');
}

async function apiGetResponse(path, signal) {
  if (!dashboardActive) throw new Error('Dashboard closed');
  const res = await client.response(path, { headers: { 'Accept': 'application/json' }, signal });
  signal?.throwIfAborted();
  requireApiAccess(res);
  if (!res.ok) {
    throw Object.assign(new Error(`HTTP ${res.status}`), { status: res.status });
  }
  return res;
}

async function apiGet(path, signal) {
  return (await apiGetResponse(path, signal)).json();
}

async function apiWrite(method, path, body) {
  const headers = { 'Accept': 'application/json' };
  if (body !== undefined) headers['Content-Type'] = 'application/json';
  const res = await client.response(path, { method, headers, body: JSON.stringify(body), cache: 'no-store' });
  requireApiAccess(res);
  if (!res.ok) {
    // The coordinator explains a rejected write in an `error` field.
    const reason = await res.json().then(json => json?.error, () => undefined);
    throw Object.assign(new Error(`HTTP ${res.status}`), { status: res.status, reason });
  }
  return res.json();
}

function apiPost(path, body = {}) {
  return apiWrite('POST', path, body);
}

function apiPut(path, body) {
  return apiWrite('PUT', path, body);
}

function apiDelete(path) {
  return apiWrite('DELETE', path);
}

function scheduleRefresh(delayMs = 140) {
  if (refreshTimer) return;
  refreshTimer = setTimeout(() => {
    refreshTimer = null;
    refreshAll();
  }, delayMs);
}

let historyInFlight = false;
let lastHistoryLoadAt = 0;
// Test history aggregates every recorded execution: refresh it at most this often, and only where it is shown.
const HISTORY_MIN_INTERVAL_MS = 10000;
const HISTORY_VIEWS = new Set(['overview', 'history']);

async function loadHistory(force = false) {
  if (historyInFlight) return;
  if (!force && (!HISTORY_VIEWS.has(state.view) || Date.now() - lastHistoryLoadAt < HISTORY_MIN_INTERVAL_MS)) {
    return;
  }
  historyInFlight = true;
  lastHistoryLoadAt = Date.now();
  try {
    const history = await apiGet('/api/v1/tests/history?limit=2000');
    state.history = Array.isArray(history) ? history : [];
    state.historyLoaded = true;
    state.historyError = false;
  } catch (err) {
    if (err.message !== 'Unauthorized') {
      state.historyError = true;
      console.warn('History refresh error:', err.message);
    }
  } finally {
    historyInFlight = false;
    if (HISTORY_VIEWS.has(state.view)) renderApp();
  }
}

async function loadWorkers() {
  const requestSeq = ++workerRequestSeq;
  const workers = await apiGet('/api/v1/workers');
  // An event can start a full refresh while a worker poll is already in progress.
  if (requestSeq !== workerRequestSeq) return false;
  state.workers = Array.isArray(workers) ? workers : [];
  return true;
}

async function pollWorkers() {
  if (refreshInFlight || workerPollInFlight) return;
  workerPollInFlight = true;
  try {
    if (await loadWorkers() && shouldPollWorkers()) {
      renderApp();
    }
  } catch (err) {
    if (err.message !== 'Unauthorized') {
      console.warn('Worker refresh error:', err.message);
    }
  } finally {
    workerPollInFlight = false;
  }
}

async function refreshAll(includeWorkers = true) {
  // One refresh at a time: events arriving meanwhile coalesce into a single follow-up refresh.
  if (refreshInFlight) {
    refreshPending = true;
    return;
  }
  refreshInFlight = true;
  activityPending = false;
  try {
    const [sessions] = await Promise.all([
      apiGet('/api/v1/sessions?limit=500&completeGroups=true'),
      includeWorkers ? loadWorkers() : Promise.resolve()
    ]);
    state.sessions = Array.isArray(sessions) ? sessions : [];
    loadHistory(); // independent: a slow history query must not hold back sessions and workers
    state.authError = '';

    // The heavy session detail is only needed on the session page.
    if (state.selectedSessionId && state.view === 'session-detail') {
      const current = state.sessionDetail && state.sessionDetail.session
        && state.sessionDetail.session.sessionId === state.selectedSessionId;
      const summary = state.sessions.find(s => s.sessionId === state.selectedSessionId);
      if (!current || state.sessionDetail.session.status === 'RUNNING') {
        const delay = DETAIL_MIN_INTERVAL_MS - (Date.now() - lastDetailLoadAt);
        if (!current || (summary && summary.status !== 'RUNNING') || delay <= 0) {
          clearTimeout(detailTimer);
          detailTimer = null;
          await loadSessionDetail(state.selectedSessionId, false);
          return; // The detail loader renders the new snapshot.
        }
        if (!detailTimer) {
          detailTimer = setTimeout(() => {
            detailTimer = null;
            if (state.view === 'session-detail' && state.selectedSessionId) loadSessionDetail(state.selectedSessionId, false);
          }, delay);
        }
      }
    } else if (state.selectedSessionId) {
      // keep the selection; its detail is loaded when the session page is shown
    } else if (state.sessions.length > 0) {
      state.selectedSessionId = state.sessions[0].sessionId;
      if (state.view === 'session-detail') {
        await loadSessionDetail(state.selectedSessionId, false);
      }
    }
    renderApp();
  } catch (err) {
    if (err.message !== 'Unauthorized') {
      console.warn('Refresh error:', err.message);
    }
  } finally {
    refreshInFlight = false;
    if (overviewRefreshing) {
      overviewRefreshing = false;
      if (state.view === 'overview') renderApp();
    }
    if (refreshPending) {
      refreshPending = false;
      scheduleRefresh();
    }
  }
}

async function loadSessionDetail(sessionId, switchView = true) {
  if (switchView) {
    if (state.linkedTestExecution?.sessionId !== sessionId) state.linkedTestExecution = null;
    state.selectedSessionId = sessionId;
    changeView('session-detail');
    state.mobileMenuOpen = false;
    syncHash();
    renderApp();
  }
  const selectionAtStart = state.selectedSessionId;
  const hashAtStart = location.hash;
  if (detailRequestInFlight?.sessionId === sessionId && detailRequestInFlight.isCurrent()) {
    if (!switchView) detailRequestInFlight.refreshPending = true;
    return;
  }
  const requestSeq = ++detailRequestSeq;
  // Opening or closing a test window changes only the end of the hash and keeps the response current.
  const isCurrent = () => requestSeq === detailRequestSeq && detailRouteOf(location.hash) === detailRouteOf(hashAtStart)
    && state.view === 'session-detail' && state.selectedSessionId === selectionAtStart;
  detailRequestInFlight = { sessionId, isCurrent, refreshPending: false };
  try {
    const detail = await apiGet(`/api/v1/sessions/${encodeURIComponent(sessionId)}`);
    if (!isCurrent()) return;
    lastDetailLoadAt = Date.now();
    state.selectedSessionId = sessionId;
    state.sessionDetail = detail;
    state.sessionDetailError = null;

    if (state.selectedPartition && Array.isArray(detail.partitions)) {
      const exact = detail.partitions.find(
        p => p.partitionId === state.selectedPartition.partitionId
          && p.attempt === state.selectedPartition.attempt
      );
      state.selectedPartition = exact || null;
    }
    if (state.selectedTestExecution && Array.isArray(detail.tests)) {
      const refreshed = detail.tests.find(t => t.id === state.selectedTestExecution.id);
      if (refreshed) state.selectedTestExecution = refreshed;
      else resetTestExecution();
    }
    resolveLinkedTestExecution();
    refreshMissingTestLog();
    loadTestLogSummaries(sessionId, Array.isArray(detail.tests) ? detail.tests : []);

    syncHash();
    renderApp();
  } catch (err) {
    if (!isCurrent() || err.message === 'Unauthorized') return;
    if (err.status === 404 && state.sessionDetail?.session?.sessionId === sessionId) state.sessionDetail = null;
    if (sessionId === state.selectedSessionId && state.sessionDetail?.session?.sessionId !== sessionId) {
      state.sessionDetailError = { sessionId, message: `Could not load build session (${err.message}).` };
      renderApp();
    }
    console.warn('Failed to load session detail:', err.message);
  } finally {
    if (requestSeq === detailRequestSeq) {
      const refreshPending = detailRequestInFlight.refreshPending;
      detailRequestInFlight = null;
      if (refreshPending && isCurrent() && !state.authError) await loadSessionDetail(sessionId, false);
    }
  }
}

function ensurePollingLoop() {
  if (pollTimer) clearInterval(pollTimer);
  pollTimer = setInterval(() => {
    if (!state.sseConnected && !state.authError) {
      if (!eventSource || eventSource.readyState === EventSource.CLOSED) {
        connectSse();
      }
      refreshAll();
      if (showsPoolData()) schedulePoolRefresh();
    } else if (activityPending && (state.view === 'sessions' || state.view === 'overview' ||
        (state.view === 'session-detail' && state.sessionDetail?.session.status === 'RUNNING'))) {
      refreshAll(state.view === 'overview');
    } else if (shouldPollWorkers()) {
      // Heartbeats update worker telemetry without publishing a lifecycle event.
      pollWorkers();
    } else if (state.sseConnected && !state.authError && !refreshInFlight && state.view === 'sessions'
        && state.sessions.some(s => s.status === 'RUNNING')) {
      refreshAll(false);
    }
  }, POLL_INTERVAL_MS);
}

function shouldPollWorkers() {
  return state.sseConnected && !state.authError && (state.view === 'overview' || state.view === 'workers');
}

function connectSse() {
  if (eventSource) {
    eventSource.close();
  }
  eventSource = new EventSource('/api/v1/events/stream?mode=dashboard');
  eventSource.onopen = () => {
    state.sseConnected = true;
    if (showsPoolData()) schedulePoolRefresh();
    renderApp();
    // Reconcile a cached session that may have been deleted while disconnected.
    if (state.view === 'session-detail' && state.sessionDetail?.session.sessionId === state.selectedSessionId) {
      loadSessionDetail(state.selectedSessionId, false);
    }
    scheduleRefresh();
  };
  eventSource.onerror = () => {
    state.sseConnected = false;
    renderApp();
  };
  eventSource.addEventListener('dashboard.updated', event => {
    const changes = JSON.parse(event.data);
    const sessionListChanged = changes.some(type => ['session.created', 'session.completed', 'session.aborted', 'session.deleted'].includes(type));
    const workerListChanged = changes.some(type => ['worker.registered', 'worker.offline', 'worker.deleted'].includes(type));
    activityPending = true;
    if (sessionListChanged || workerListChanged) {
      scheduleRefresh();
      // A deleted session can be outside the limited session list.
      if (state.view === 'session-detail' && changes.includes('session.deleted') && state.selectedSessionId) {
        loadSessionDetail(state.selectedSessionId, false);
      }
    } else if (!['workers', 'sessions', 'overview', 'session-detail'].includes(state.view)) {
      scheduleRefresh();
    }
    if ((showsPoolData() && changes.some(type => type.startsWith('pool.')))
        || (state.view === 'pools' && changes.some(type => type.startsWith('worker.')))) {
      schedulePoolRefresh();
    }
    // Builds change demand without changing the pool: read the count again, not the whole page.
    if (state.view === 'pools' && changes.some(type => type === 'work.submitted'
        || type.startsWith('session.') || type.startsWith('partition.'))) {
      refreshDemand();
    }
  });
}

function toggleTheme() {
  state.theme = state.theme === 'light' ? 'dark' : 'light';
  localStorage.setItem(STORAGE_THEME_KEY, state.theme);
  document.documentElement.setAttribute('data-theme', state.theme);
  updateChrome();
}

async function handleAbortSession(sessionId) {
  try {
    await apiPost(`/api/v1/sessions/${encodeURIComponent(sessionId)}/abort`, {
      reason: 'Aborted from Citrus Distribution UI'
    });
    await refreshAll();
    showToast(`Aborted session ${sessionId}`);
  } catch (err) {
    if (err.message !== 'Unauthorized') {
      showToast(`Failed to abort session: ${err.message}`);
    }
  }
}

function formatDuration(ms) {
  if (!ms || ms <= 0) return '0ms';
  if (ms < 1000) return `${ms}ms`;
  const sec = ms / 1000;
  if (sec < 60) return `${sec.toFixed(1)}s`;
  const roundedSeconds = Math.round(sec);
  const m = Math.floor(roundedSeconds / 60);
  const rem = roundedSeconds % 60;
  return `${m}m ${rem}s`;
}

function formatAgo(epochMs) {
  if (!epochMs || epochMs <= 0) return '—';
  const diffSec = Math.max(0, Math.floor((Date.now() - epochMs) / 1000));
  if (diffSec < 5) return 'just now';
  if (diffSec < 60) return `${diffSec}s ago`;
  if (diffSec < 3600) return `${Math.floor(diffSec / 60)}m ago`;
  if (diffSec < 86400) return `${Math.floor(diffSec / 3600)}h ago`;
  return new Date(epochMs).toLocaleDateString();
}

function shortClass(fqcn) {
  if (!fqcn) return '';
  const parts = fqcn.split('.');
  return parts[parts.length - 1];
}

function statusBadge(status) {
  const s = (status || 'UNKNOWN').toUpperCase();
  return html`<span class=${`badge badge-${s.toLowerCase()}`}>${s}</span>`;
}

function updateChrome() {
  if (dashboardActive) return renderApp();
  const shell = document.querySelector('[data-settings-page]');
  const publicBar = document.querySelector('[data-public] .topbar');
  if (publicBar) publicBar.replaceWith(publicHeader());
  if (shell) {
    shell.querySelector('.topbar').replaceWith(renderTopbar());
    shell.querySelector('.sidebar').replaceWith(renderSidebar(shell.dataset.settingsPage));
  }
}

function renderTopbar() {
  return html`
    <header class="topbar">
      <div class="topbar-left">
        <button
          class="icon-btn mobile-only"
          aria-label="Toggle navigation menu" aria-expanded=${state.mobileMenuOpen}
          onClick=${() => { state.mobileMenuOpen = !state.mobileMenuOpen; updateChrome(); }}
        >
          ☰ Menu
        </button>
        <button
          class="icon-btn desktop-only"
          aria-label="Collapse sidebar" aria-expanded=${!state.sidebarCollapsed}
          title="Collapse / expand sidebar"
          onClick=${() => { state.sidebarCollapsed = !state.sidebarCollapsed; updateChrome(); }}
        >
          ${state.sidebarCollapsed ? '»' : '«'}
        </button>
        <a class="brand" href="#overview">
          ${citrusLogoSvg()}
          ${brandWords()}
        </a>
      </div>

      <div class="topbar-right">
        ${dashboardActive ? html`<span class="connection-help">
          <span class=${`sse-pill ${state.sseConnected ? '' : 'offline'}`} tabindex="0"
              data-focus-id="connection-status" aria-describedby="connection-tooltip">
            <span class="sse-dot" aria-hidden="true"></span>
            ${state.sseConnected ? 'Live SSE' : 'Polling'}
          </span>
          <span id="connection-tooltip" role="tooltip">
            ${state.sseConnected
              ? 'The coordinator sends updates to this dashboard as tests run.'
              : 'While the live connection is unavailable, the dashboard checks the coordinator for updates.'}
          </span>
        </span>` : null}
        <button class="icon-btn" onClick=${toggleTheme} aria-label="Toggle dark or light theme">
          ${state.theme === 'light' ? '☾ Dark' : '☀ Light'}
        </button>
      </div>
    </header>
  `;
}

function renderSidebar(settingsPage) {
  const activeWorkers = state.workers.filter(w => w.state !== 'OFFLINE').length;
  const flakyCount = state.history.filter(h => h.flakyRuns > 0).length;
  const classes = [
    'sidebar',
    state.sidebarCollapsed ? 'collapsed' : '',
    state.mobileMenuOpen ? 'mobile-open' : ''
  ].filter(Boolean).join(' ');

  const navItem = (id, label, iconPath, badgeVal, onOpen) => html`
    <button
      data-view=${id}
      aria-current=${!settingsPage && state.view === id ? 'page' : undefined}
      class=${`nav-btn ${!settingsPage && state.view === id ? 'active' : ''}`}
      aria-label=${label}
      data-nav-label=${label}
      title=${state.sidebarCollapsed ? undefined : onOpen ? 'Show tests recovered on retry' : label}
      onClick=${() => {
        if (settingsPage) {
          location.hash = id;
          return;
        }
        if (onOpen) {
          onOpen();
          return;
        }
        if (id === 'session-detail') {
          const sessionId = state.selectedSessionId || state.sessions[0]?.sessionId;
          if (sessionId && state.sessionDetail?.session?.sessionId !== sessionId) {
            loadSessionDetail(sessionId);
            return;
          }
        }
        setView(id);
      }}
    >
      <span class="nav-btn-left">
        <svg class="nav-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor"
          stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
          <path d=${iconPath} />
        </svg>
        <span class="nav-label">${label}</span>
      </span>
      ${badgeVal !== null && badgeVal !== undefined ? html`<span class="nav-badge">${badgeVal}</span>` : null}
    </button>
  `;

  return html`
    <aside class=${classes}>
      <div class="nav-group">
        <div class="nav-section-label">Observability</div>
        ${navItem('overview', 'Overview', 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z', null)}
        ${navItem('sessions', 'Build Sessions', 'M4 4h16v16H4z M8 9h8 M8 15h8', state.sessions.length)}
        ${navItem('session-detail', 'Session Waterfall', 'M3 4v16h18 M6 7h6 M10 11h7 M15 15h5', state.sessionDetail ? state.sessionDetail.session.status : null)}
        ${navItem('usage', 'Historical Usage', 'M12 3a9 9 0 1 0 9 9h-9z M15 3.5a8 8 0 0 1 5.5 5.5H15z', null)}
        <div class="nav-section-label" style="margin-top:10px">Infrastructure & Quality</div>
        ${navItem('workers', 'Workers', 'M3 4h18v6H3z M3 14h18v6H3z M6.5 7h1 M6.5 17h1', `${activeWorkers}/${state.workers.length}`)}
        ${navItem('pools', 'Worker Pools', 'M8 3h8v5H8z M12 8v4 M6 16v-4h12v4 M3 16h6v5H3z M15 16h6v5h-6z', null)}
        ${navItem('history', 'Test History & Flakiness', 'M3 12h4l3-8 4 16 3-8h4',
          flakyCount > 0 ? `${flakyCount} flaky` : (state.historyLoaded ? state.history.length : null), flakyCount > 0 ? openFlakyHistory : null)}
      </div>

      <div class="sidebar-footer">
        ${accountMenu(client.account, settingsPage)}
        <div class="sidebar-footer-text">Powered by <strong>Citrus™</strong></div>
      </div>
    </aside>
  `;
}

function refreshOverview() {
  if (overviewRefreshing) return;
  overviewRefreshing = true;
  renderApp();
  refreshAll();
}

function groupWorkersByPool(workers) {
  const groups = new Map((state.pools || []).map(pool =>
    [pool.poolId, { name: pool.displayName, workers: [] }]));
  const unpooled = { name: 'Unpooled Workers', workers: [] };
  for (const worker of workers) {
    if (!worker.poolId) {
      unpooled.workers.push(worker);
      continue;
    }
    if (!groups.has(worker.poolId)) {
      groups.set(worker.poolId, { name: worker.poolDisplayName || worker.poolId, workers: [] });
    }
    const group = groups.get(worker.poolId);
    group.workers.push(worker);
    if (warningList(worker).some(w => w.code === 'POOL_DELETED')) group.deleted = true;
  }
  return [...groups.values(), ...(unpooled.workers.length ? [unpooled] : [])];
}

function renderPoolHealth({ name, workers, deleted }) {
  const online = workers.filter(w => w.state !== 'OFFLINE');
  const offline = workers.length - online.length;
  const draining = online.filter(w => w.state === 'DRAINING').length;
  const lowDisk = online.filter(isLowDisk).length;
  const warnings = online.filter(w => warningList(w).length).length;
  const slots = online.reduce((sum, w) => sum + (w.connectedSlots ?? 1), 0);
  const active = online.reduce((sum, w) => sum + (w.activePartitionIds?.length ?? Number(Boolean(w.activePartitionId))), 0);
  return html`<li class="pool-health-row">
    <div class="pool-health-heading">
      ${originIndicator(workers.map(w => w.origin), 'Workers', true)}<strong>${name}</strong>
    </div>
    ${workers.length ? html`<div class="pool-health-metrics">
      <div>
        <span>Workers online</span><strong>${online.length}<small> / ${workers.length}</small></strong>
        <progress aria-label="Workers online" value=${online.length} max=${workers.length}></progress>
      </div>
      <div>
        <span>Slots in use</span><strong>${active}<small> / ${slots}</small></strong>
        <progress aria-label="Slots in use" value=${active} max=${slots || 1}></progress>
      </div>
    </div>` : html`<span class="muted">No registered workers</span>`}
    <div class="overview-worker-badges">
      ${deleted ? html`<span class="badge badge-offline">Pool deleted</span>` : null}
      ${offline ? html`<span class="badge badge-offline">${offline} offline</span>` : null}
      ${draining ? html`<span class="badge badge-warning">${draining} draining</span>` : null}
      ${lowDisk ? html`<span class="badge badge-failed">${lowDisk} low disk</span>` : null}
      ${warnings ? html`<span class="badge badge-warning">${warnings} with warnings</span>` : null}
    </div>
  </li>`;
}

function renderOverview() {
  const workerGroups = groupWorkersByPool(state.workers);
  const totalSessions = state.sessions.length;
  const passedSessions = state.sessions.filter(s => s.status === 'PASSED').length;
  const failedSessions = state.sessions.filter(s => s.status === 'FAILED').length;
  const runningSessions = state.sessions.filter(s => s.status === 'RUNNING').length;
  const completedCount = passedSessions + failedSessions;
  const passRate = completedCount > 0 ? Math.round((passedSessions / completedCount) * 100) : 100;

  const onlineWorkers = state.workers.filter(w => w.state !== 'OFFLINE').length;
  const busyWorkers = state.workers.filter(w => w.state === 'BUSY').length;

  let totalBlobs = 0;
  let cachedBlobs = 0;
  let totalSerial = 0;
  let totalWall = 0;
  for (const s of state.sessions) {
    totalBlobs += s.totalBlobs || 0;
    cachedBlobs += s.cachedBlobs || 0;
    if (s.serialDurationMs > 0 && s.wallDurationMs > 0) {
      totalSerial += s.serialDurationMs;
      totalWall += s.wallDurationMs;
    }
  }
  const cacheHitPct = totalBlobs > 0 ? ((cachedBlobs / totalBlobs) * 100).toFixed(1) : '0.0';
  const avgSpeedup = totalWall > 0 ? `${(totalSerial / totalWall).toFixed(1)}x` : '1.0x';
  const flakySuites = state.history.filter(h => h.flakyRuns > 0).length;

  return html`
    <div>
      <div class="page-header overview-header">
        <div>
          <h1 class="page-title">Test Distribution Control Plane</h1>
          <p class="page-subtitle">Real-time LPT partition scheduling, content-addressed classpath & workspace caching, and test execution telemetry.</p>
        </div>
        <button type="button" class="btn overview-refresh" aria-busy=${String(overviewRefreshing)}
            onClick=${refreshOverview}>
          <svg width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor"
               stroke-width="2" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
            <path d="M20 7v5h-5 M19.5 12a7.5 7.5 0 1 0-2.2 5.3"></path>
          </svg>
          ${overviewRefreshing ? 'Refreshing…' : 'Refresh'}
        </button>
      </div>

      <div class="kpi-grid">
        <div class="kpi-card">
          <div class="kpi-label">Build Sessions</div>
          <div class="kpi-value">${totalSessions}</div>
          <div class="kpi-meta">${runningSessions} active · ${failedSessions} failed</div>
        </div>
        <div class="kpi-card accent-emerald">
          <div class="kpi-label">Session Pass Rate</div>
          <div class="kpi-value">${passRate}%</div>
          <div class="kpi-meta">${passedSessions} passed completed runs</div>
        </div>
        <div class="kpi-card accent-blue">
          <div class="kpi-label">Online Workers</div>
          <div class="kpi-value">${onlineWorkers} / ${state.workers.length}</div>
          <div class="kpi-meta">${busyWorkers} executing partitions now</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">Distribution Speedup</div>
          <div class="kpi-value">${avgSpeedup}</div>
          <div class="kpi-meta">${formatDuration(totalSerial)} serial vs ${formatDuration(totalWall)} wall</div>
        </div>
        <div class="kpi-card accent-emerald">
          <div class="kpi-label">Blob Cache Efficiency</div>
          <div class="kpi-value">${cacheHitPct}%</div>
          <div class="kpi-meta">${cachedBlobs} / ${totalBlobs} SHA-256 artifacts reused</div>
        </div>
        <div class="kpi-card accent-amber">
          <div class="kpi-label">Flaky Tests Detected</div>
          <div class="kpi-value">${state.historyLoaded ? flakySuites : '—'}</div>
          <div class="kpi-meta">Passed on automatic worker retry</div>
        </div>
      </div>

      <div class="overview-grid">
        <div class="card">
          <div class="card-header">
            <h2 class="card-title">Recent Build Sessions</h2>
            <button class="btn btn-sm" onClick=${() => setView('sessions')}>View All →</button>
          </div>
          ${renderSessionsTable(groupSessions(state.sessions).slice(0, 6))}
        </div>

        <div class="card pool-health-card">
          <div class="card-header">
            <h2 class="card-title">Worker Health by Pool</h2>
            <button class="btn btn-sm" onClick=${() => setView('workers')}>View Workers →</button>
          </div>
          <div class="card-body">
            ${state.poolListError ? html`<p role="status">${state.poolListError}</p>` : null}
            ${workerGroups.length
              ? html`<ul class="pool-health-list">${workerGroups.map(renderPoolHealth)}</ul>`
              : html`<div class="empty-state">No workers registered yet.</div>`}
          </div>
        </div>
      </div>
    </div>
  `;
}

function trashIcon() {
  return html`<svg width="17" height="17" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.7" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M4 7h16m-11 0V4h6v3M6.5 7l1 13h9l1-13M10 10.5v6m4-6v6"/>
      </svg>`;
}

const deleteTargets = {
  worker: {
    title: 'Delete offline worker?',
    detail: 'This worker will be removed from the worker list.',
    conflict: 'The worker is online. Wait for it to go offline before deleting it.',
    path: id => `/api/v1/workers/${encodeURIComponent(id)}`
  },
  session: {
    title: 'Delete session?',
    detail: 'This session and its test results will be permanently deleted.',
    conflict: 'Wait for the session to finish before deleting it.',
    path: id => `/api/v1/sessions/${encodeURIComponent(id)}`
  },
  group: {
    title: 'Delete shard group?',
    detail: 'All sessions in this group and their test results will be permanently deleted.',
    conflict: 'Wait for every shard to finish before deleting this group.',
    path: id => `/api/v1/run-groups?name=${encodeURIComponent(id)}`
  }
};

function deleteRecordButton(type, id, running = false) {
  if (!permissions().admin) return null;
  const label = 'Delete ' + type;
  const focusId = `delete-${type}-${id}`;
  return html`<button class="record-delete" type="button" disabled=${running}
    aria-label=${label + ' ' + id} data-focus-id=${focusId}
    title=${running ? 'Wait for all shards to finish' : label}
    onClick=${event => {
      event.stopPropagation();
      openDeleteDialog(type, id, focusId, label);
    }}>${trashIcon()}</button>`;
}

function openDeleteDialog(type, id, focusId, action) {
  const target = deleteTargets[type];
  const dialog = html`<dialog class="record-delete-dialog" aria-labelledby="delete-title" aria-describedby="delete-target delete-detail">
    <div class="delete-content">
      <header class="delete-heading">
        <span class="delete-emblem">${trashIcon()}</span>
        <h2 id="delete-title">${target.title}</h2>
      </header>
      <p id="delete-detail" aria-live="polite">${type === 'group' ? 'Counting shards and test results…' : target.detail}</p>
      <div id="delete-target" class="delete-target mono">${id}</div>
      <p role="alert" hidden></p>
    </div>
    <div class="delete-actions">
      <button class="btn" type="button" autofocus onClick=${() => dialog.close()}>Cancel</button>
      <button class="btn btn-danger" type="button" disabled=${type === 'group'} onClick=${confirmDeletion}>${action}</button>
    </div>
  </dialog>`;
  let pending = false;
  let preview;
  async function loadGroupPreview() {
    const detail = dialog.querySelector('#delete-detail');
    const confirm = dialog.querySelector('.btn-danger');
    confirm.disabled = true;
    try {
      preview = await apiGet(target.path(id));
      const { shardCount, resultCount, running } = preview;
      if (!shardCount || running) {
        detail.textContent = running ? target.conflict : 'This shard group has already been deleted.';
        return;
      }
      detail.textContent = `This will permanently delete ${shardCount.toLocaleString()} ${shardCount === 1 ? 'shard' : 'shards'} and ${resultCount.toLocaleString()} test ${resultCount === 1 ? 'result' : 'results'}.`;
      confirm.disabled = false;
    } catch {
      detail.textContent = 'Could not load the deletion counts. Close this dialog and try again.';
    }
  }
  async function confirmDeletion() {
    if (pending) return;
    pending = true;
    const buttons = dialog.querySelectorAll('button');
    const error = dialog.querySelector('[role="alert"]');
    error.hidden = true;
    buttons.forEach(button => { button.disabled = true; });
    buttons[1].textContent = 'Deleting…';
    try {
      const counts = type === 'group' ? `&expectedCounts=${preview.shardCount}:${preview.resultCount}` : '';
      await apiDelete(target.path(id) + counts);
    } catch (err) {
      if (err.status !== 404) {
        pending = false;
        error.textContent = err.status === 409 ? target.conflict : `Deletion failed. ${err.message}`;
        error.hidden = false;
        buttons.forEach(button => { button.disabled = false; });
        buttons[1].textContent = action;
        buttons[0].focus();
        if (type === 'group' && err.status === 412) {
          error.textContent = 'This group changed. Review the updated counts before deleting.';
          await loadGroupPreview();
        }
        return;
      }
    }
    if (!dialog.isConnected) return;
    if (type === 'group') state.expandedRunGroups.delete(id);
    try {
      await refreshAll();
    } finally {
      // The record is already deleted; a failed refresh must not leave the dialog locked.
      pending = false;
      dialog.close();
    }
  }
  dialog.addEventListener('cancel', event => { if (pending) event.preventDefault(); });
  dialog.addEventListener('close', () => {
    if (!dialog.isConnected) return;
    dialog.remove();
    const trigger = document.querySelector(`[data-focus-id="${CSS.escape(focusId)}"]`);
    const searchId = type === 'worker' ? 'workers-search' : 'sessions-search';
    (trigger || document.querySelector(`[data-focus-id="${searchId}"]`))?.focus();
  }, { once: true });
  document.body.append(dialog);
  dialog.showModal();
  if (type === 'group') loadGroupPreview();
}

// Preserve newest-first order and paginate whole groups, so a shard stays with its siblings.
function groupSessions(sessions) {
  const rows = [];
  const groups = new Map();
  for (const session of sessions) {
    if (!session.runGroup) {
      rows.push(session);
      continue;
    }
    if (!groups.has(session.runGroup)) {
      const group = { runGroup: session.runGroup, shards: [] };
      groups.set(session.runGroup, group);
      rows.push(group);
    }
    groups.get(session.runGroup).shards.push(session);
  }
  return rows;
}

function renderLocationCounts(counts) {
  return counts?.local > 0 ? html`<div class="kpi-meta">Distinct tests · ${counts.local.toLocaleString()} local · ${counts.workers.toLocaleString()} on workers</div>` : null;
}

function gitLabel(value) {
  const label = value?.trim();
  return label && label.toLowerCase() !== 'unknown' ? label : '—';
}

function renderRunGroup(group, showActions) {
  const expanded = state.expandedRunGroups.has(group.runGroup);
  const shards = group.shards;
  const counts = new Map();
  for (const shard of shards) counts.set(shard.status, (counts.get(shard.status) || 0) + 1);
  const locations = shards.every(s => s.executionCounts) ? shards.reduce((sum, s) => ({
    local: sum.local + s.executionCounts.local,
    workers: sum.workers + s.executionCounts.workers
  }), { local: 0, workers: 0 }) : null;
  const tests = shards.reduce((sum, shard) => sum + shard.totalTests, 0);
  const startedAt = Math.min(...shards.map(s => s.startedAt));
  const finishedAt = counts.has('RUNNING') ? Date.now() : Math.max(...shards.map(s => s.finishedAt));
  const branches = new Set(shards.map(s => gitLabel(s.gitBranch)));
  const commits = new Set(shards.map(s => gitLabel(s.gitCommit)));
  const action = expanded ? 'Hide' : 'Show';
  return html`<tr class="shard-group-row">
    <td>
      <div class="origin-line"><strong>Sharded build</strong>${submissionButton(shards, group.runGroup)}</div>
      <div class="shard-group-id mono">${group.runGroup}</div>
      <button class="btn btn-sm" type="button" data-focus-id=${'run-group-' + group.runGroup}
        aria-label=${action + ' shards for ' + group.runGroup}
        aria-expanded=${String(expanded)} onClick=${() => {
          if (expanded) state.expandedRunGroups.delete(group.runGroup);
          else state.expandedRunGroups.add(group.runGroup);
          renderApp();
        }}>${action} ${shards.length} ${shards.length === 1 ? 'shard' : 'shards'}</button>
    </td>
    <td>${branches.size === 1 ? gitLabel(shards[0].gitBranch) : 'Multiple branches'}
      <div class="shard-group-id mono">${commits.size === 1 ? gitLabel(shards[0].gitCommit).slice(0, 10) : 'Multiple commits'}</div>
    </td>
    <td><div class="shard-status-list">${[...counts].map(([status, count]) => html`
      <span class=${'badge badge-' + status.toLowerCase()}>${count} ${status.toLowerCase()}</span>
    `)}</div></td>
    <td><strong>${tests.toLocaleString()}</strong>${renderLocationCounts(locations)}</td>
    <td>—</td>
    <td class="mono">${formatDuration(Math.max(0, finishedAt - startedAt))}</td>
    <td>${formatAgo(startedAt)}</td>
    ${showActions ? html`<td>${deleteRecordButton('group', group.runGroup, counts.has('RUNNING'))}</td>` : null}
  </tr>`;
}

function renderSpeedupBadge(session, detail = false) {
  const { serialDurationMs, wallDurationMs } = session;
  if (!(serialDurationMs > 0 && wallDurationMs > 0)) return null;
  const ratio = (serialDurationMs / wallDurationMs).toFixed(1);
  const id = 'speedup-' + session.sessionId;
  const tip = html`<span id=${id} class="speedup-tip" role="tooltip" popover="manual">
    <strong>Estimated test speedup</strong>
    <span>${formatDuration(serialDurationMs)} of test time ÷ ${formatDuration(wallDurationMs)} elapsed</span>
    About ${ratio} seconds of test time per second of elapsed time, counting tests that ran together.
  </span>`;
  function show(event) {
    showHint(event.currentTarget, tip);
  }
  return html`<span><button type="button" class="speedup-badge" aria-describedby=${id}
    aria-label=${ratio + ' times estimated test speedup'} data-focus-id=${id + '-badge'}
    onMouseEnter=${show} onFocus=${show} onMouseLeave=${e => { if (!e.currentTarget.matches(':focus')) tip.hidePopover(); }}
    onBlur=${() => tip.hidePopover()} onClick=${e => { e.stopPropagation(); show(e); }}
    onKeyDown=${e => { if (e.key === 'Escape') tip.hidePopover(); }}>
    ${ratio}x${detail ? ' speedup' : ''}
  </button>${tip}</span>`;
}

function renderSessionsTable(rows, showActions = false) {
  if (!rows || rows.length === 0) {
    return html`<div class="empty-state">No matching build sessions found.</div>`;
  }
  return html`
    <div class="table-wrap" data-scroll-key="sessions">
      <table>
        <thead>
          <tr>
            <th>Session</th>
            <th>Branch / Commit</th>
            <th>Status</th>
            <th>Tests</th>
            <th>Cache Hit</th>
            <th>Wall / Speedup</th>
            <th>Started</th>
            ${showActions ? html`<th>Actions</th>` : null}
          </tr>
        </thead>
        ${rows.map(row => html`<tbody class=${row.shards ? 'shard-group' : undefined}
            aria-label=${row.shards ? row.runGroup : undefined}>
          ${(row.shards && state.expandedRunGroups.has(row.runGroup) ? [row, ...row.shards] : [row]).map(s => {
            if (s.shards) return renderRunGroup(s, showActions);
            const total = Math.max(1, s.totalTests || (s.passedTests + s.failedTests + s.skippedTests));
            const passPct = Math.round(((s.passedTests || 0) / total) * 100);
            const failPct = Math.round(((s.failedTests || 0) / total) * 100);
            const skipPct = Math.max(0, 100 - passPct - failPct);
            const cachePct = s.totalBlobs > 0 ? `${Math.round((s.cachedBlobs / s.totalBlobs) * 100)}%` : '—';
            const wallLabel = s.wallDurationMs > 0
              ? formatDuration(s.wallDurationMs)
              : (s.status === 'RUNNING' ? `live · ${formatDuration(Math.max(0, Date.now() - s.startedAt))}` : '—');
            return html`
              <tr class="clickable-row" onClick=${() => loadSessionDetail(s.sessionId, true)}>
                <td>
                  ${s.runGroup ? html`<div class="shard-child">
                    <div class="origin-line"><strong>${s.projectName || 'Shard'}</strong>${submissionButton([s])}</div>
                    <div class="mono shard-group-id">${s.sessionId}</div>
                  </div>` : html`
                    <div class="origin-line"><strong class="mono" style="color:var(--citrus-orange-deep)">${s.sessionId}</strong>${submissionButton([s])}</div>
                    <div style="font-size:11.5px;color:var(--text-muted)">${s.projectName || 'unnamed project'}</div>
                  `}
                  ${Array.isArray(s.modules) && s.modules.length > 0 ? html`
                    <div class="session-modules" title=${s.modules.join('\n')}>${modulesLabel(s)}</div>
                  ` : null}
                </td>
                <td>
                  <div style="font-weight:600">${gitLabel(s.gitBranch)}</div>
                  <div class="mono" style="font-size:11.5px;color:var(--text-muted)">${gitLabel(s.gitCommit).slice(0, 10)}</div>
                </td>
                <td title=${s.failureReason || ''}>${statusBadge(s.status)}</td>
                <td>
                  <div style="font-size:12.5px;font-weight:600;margin-bottom:4px">
                    <span style="color:var(--emerald-text)">${s.passedTests}✓</span> ·
                    <span style="color:var(--rose-text)"> ${s.failedTests}✗</span> ·
                    <span style="color:var(--text-muted)"> ${s.skippedTests}↷</span>
                    ${s.totalTests > 0 ? html` <span style="color:var(--text-muted);font-weight:500">/ ${s.totalTests}</span>` : null}
                  </div>
                  <div class="progress-mini">
                    <span class="progress-seg-pass" style=${`width:${passPct}%`}></span>
                    <span class="progress-seg-fail" style=${`width:${failPct}%`}></span>
                    <span class="progress-seg-skip" style=${`width:${skipPct}%`}></span>
                  </div>
                  ${renderLocationCounts(s.executionCounts)}
                </td>
                <td class="mono">${cachePct}</td>
                <td>
                  <span class="mono">${wallLabel}</span>
                  ${renderSpeedupBadge(s)}
                </td>
                <td style="color:var(--text-muted);font-size:12.5px">${formatAgo(s.startedAt)}</td>
                ${showActions ? html`<td>${s.status !== 'RUNNING' ? deleteRecordButton('session', s.sessionId) : null}</td>` : null}
              </tr>
            `;
          })}
        </tbody>`)}
      </table>
    </div>
  `;
}

function renderSessionResults() {
  const q = state.sessionQuery.trim().toLowerCase();
  const matches = s => {
    if (state.sessionStatusFilter !== 'ALL' && s.status !== state.sessionStatusFilter) return false;
    if (!q) return true;
    return (s.sessionId || '').toLowerCase().includes(q)
      || (s.gitBranch || '').toLowerCase().includes(q)
      || (s.gitCommit || '').toLowerCase().includes(q)
      || (s.projectName || '').toLowerCase().includes(q)
      || (s.runGroup || '').toLowerCase().includes(q);
  };
  const filtered = groupSessions(state.sessions).filter(row => row.shards ? row.shards.some(matches) : matches(row));

  const page = paginate('sessions', filtered, 25, `${state.sessionStatusFilter}|${q}`);
  return html`<div class="card" id="session-results">${renderSessionsTable(page.items, true)}${page.controls}</div>`;
}

function renderSessionsExplorer() {
  const statuses = ['ALL', 'RUNNING', 'PASSED', 'FAILED', 'ABORTED'];
  return html`
    <div>
      <div class="page-header">
        <div>
          <h1 class="page-title">Build Sessions Explorer</h1>
          <p class="page-subtitle">Inspect distributed build sessions, artifact cache hit rates, and test outcomes.</p>
        </div>
      </div>

      <div class="toolbar">
        <input
          class="search-input explorer-search"
          data-focus-id="sessions-search"
          type="search"
          aria-label="Filter sessions by session ID, run group, branch, commit, or project"
          placeholder="Session, group, branch, commit, or project"
          value=${state.sessionQuery}
          onInput=${e => {
            state.sessionQuery = e.target.value;
            document.getElementById('session-results').replaceWith(renderSessionResults());
          }}
        />
        <div class="pill-group">
          ${statuses.map(st => html`
            <button
              class=${`filter-pill ${state.sessionStatusFilter === st ? 'active' : ''}`}
              aria-pressed=${String(state.sessionStatusFilter === st)} data-focus-id=${`session-status-${st}`}
              onClick=${() => { state.sessionStatusFilter = st; renderApp(); }}
            >${st}</button>
          `)}
        </div>
      </div>

      ${renderSessionResults()}
    </div>
  `;
}

// One color per module, stable for a session: modules in the order they started (reactor order).
const MODULE_PALETTE = ['#10b981', '#6366f1', '#f97316', '#0ea5e9', '#d946ef', '#84cc16', '#eab308', '#14b8a6', '#f43f5e', '#8b5cf6'];

function moduleOrder(session, partitions) {
  const ordered = Array.isArray(session.modules) ? [...session.modules] : [];
  const byStart = [...partitions].sort((a, b) => (a.startedAt || 0) - (b.startedAt || 0));
  for (const p of byStart) {
    const m = p.moduleName || 'default';
    if (!ordered.includes(m)) ordered.push(m);
  }
  return ordered;
}

function moduleColor(modules, moduleName) {
  const idx = modules.indexOf(moduleName || 'default');
  return MODULE_PALETTE[(idx < 0 ? 0 : idx) % MODULE_PALETTE.length];
}

function modulesLabel(session) {
  const modules = Array.isArray(session.modules) ? session.modules : [];
  return modules.length === 1 ? modules[0] : `${modules.length} modules`;
}

// Client-side pagination: one page of items plus pager controls; the page is remembered per table and clamped when
// filters shrink the list. `context` names the session and filters the list depends on: when it changes, the table
// returns to its first page.
function paginate(key, items, pageSize = 25, context = '') {
  if (state.pageContexts[key] !== context) {
    state.pageContexts[key] = context;
    state.pages[key] = 0;
  }
  const total = items.length;
  const pageCount = Math.max(1, Math.ceil(total / pageSize));
  const page = Math.min(Math.max(0, state.pages[key] || 0), pageCount - 1);
  const go = target => { state.pages[key] = target; renderApp(); };
  const from = total === 0 ? 0 : page * pageSize + 1;
  const to = Math.min(total, (page + 1) * pageSize);
  return {
    items: items.slice(page * pageSize, (page + 1) * pageSize),
    controls: total <= pageSize ? null : html`
      <div class="pager">
        <span>Showing ${from}–${to} of ${total}</span>
        <button class="btn btn-sm" disabled=${page === 0} onClick=${() => go(0)}>« First</button>
        <button class="btn btn-sm" disabled=${page === 0} onClick=${() => go(page - 1)}>‹ Prev</button>
        <span class="mono">Page ${page + 1} / ${pageCount}</span>
        <button class="btn btn-sm" disabled=${page >= pageCount - 1} onClick=${() => go(page + 1)}>Next ›</button>
        <button class="btn btn-sm" disabled=${page >= pageCount - 1} onClick=${() => go(pageCount - 1)}>Last »</button>
      </div>
    `
  };
}

// Bar labels always stay inside their bar: shortened with an ellipsis to fit, or omitted when nothing readable fits.
// The full partition id is always in the bar's tooltip.
const BAR_LABEL_CHAR_PX = 6.8;
const BAR_LABEL_PADDING_PX = 16;

function fitBarLabel(label, barWidth) {
  const maxChars = Math.floor((barWidth - BAR_LABEL_PADDING_PX) / BAR_LABEL_CHAR_PX);
  if (label.length <= maxChars) {
    return label;
  }
  const distinctive = label.replace(/^part-/, '');  // every partition id shares this prefix
  if (distinctive.length <= maxChars) {
    return distinctive;
  }
  return maxChars >= 5 ? `${distinctive.slice(0, maxChars - 1)}…` : '';
}

function fitWorkerLaneLabel(label) {
  const characters = Array.from(label);
  return characters.length <= 16 ? label : `${characters.slice(0, 15).join('')}…`;
}

// Between two modules, no partition of the session may run on a worker: Maven then builds, runs tests on its own host
// or waits for a free worker. The session does not record which.
function idleWorkerGaps(partitions, endOf) {
  const started = partitions.filter(p => p.startedAt > 0).sort((a, b) => a.startedAt - b.startedAt);
  const gaps = [];
  let latest = null;
  for (const p of started) {
    const previousEnd = latest ? endOf(latest) : 0;
    if (latest?.finishedAt > 0 && latest.moduleName && p.moduleName &&
        latest.moduleName !== p.moduleName && previousEnd < p.startedAt) {
      gaps.push({ start: previousEnd, end: p.startedAt, from: latest.moduleName, to: p.moduleName });
    }
    if (endOf(p) > previousEnd) {
      latest = p;
    }
  }
  return gaps;
}

function toggleWaterfall() {
  state.waterfallExpanded = !state.waterfallExpanded;
  renderApp();
  document.querySelector('[data-focus-id="waterfall-toggle"]')?.focus();
}

function renderModuleLegend(modules, filters, hasWait, hasOtherShards) {
  function select(module) {
    filters.module = filters.module === module ? '' : module;
    renderApp();
  }
  function moduleButton(name) {
    return html`<button type="button" class="legend-item module-filter" data-focus-id=${'waterfall-module-' + name}
        aria-pressed=${String(filters.module === name)} onClick=${() => select(name)}>
      <span class="legend-swatch" style=${`background:${moduleColor(modules, name)}`}></span> ${name}</button>`;
  }
  function choices() {
    const query = filters.moduleQuery.trim().toLowerCase();
    const matches = modules.filter(name => name.toLowerCase().includes(query));
    return html`<div class="waterfall-legend module-choices">
      <button type="button" class="legend-item module-filter" data-focus-id="waterfall-all-modules"
          aria-pressed=${String(!filters.module)} onClick=${() => select('')}>All modules</button>
      ${filters.module && !matches.includes(filters.module) ? moduleButton(filters.module) : null}
      ${matches.map(moduleButton)}
      ${query && !matches.length ? html`<span role="status">No matching modules</span>` : null}
    </div>`;
  }
  return html`
      <div class="module-legend">
        <input class="search-input module-legend-search" type="search" data-focus-id="waterfall-module-search"
            aria-label="Search modules" placeholder="Search modules…" value=${filters.moduleQuery}
            onInput=${event => {
              filters.moduleQuery = event.target.value;
              event.target.parentElement.querySelector('.module-choices').replaceWith(choices());
            }} />
        ${choices()}
      </div>
      <div class="waterfall-legend">
        ${hasWait ? html`<span class="legend-item"><span class="legend-swatch" style="background:#fbbf24"></span>Waiting for first assignment</span>` : null}
        ${hasOtherShards ? html`<span class="legend-item"><span class="legend-swatch waterfall-other-shard-swatch"></span>Busy with another group</span>` : null}
        <span class="legend-item legend-outline"><span class="legend-swatch legend-swatch-outline" style="border-color:#ef4444"></span> Failed</span>
        <span class="legend-item legend-outline"><span class="legend-swatch legend-swatch-outline" style="border-color:#3b82f6;border-style:dashed"></span> Running</span>
        <span class="legend-item legend-outline"><span class="legend-swatch legend-swatch-outline" style="border-color:#f59e0b;border-style:dashed"></span> Lost / Requeued</span>
        <span style="margin-left:auto;font-size:12px;color:var(--text-muted)">Hover a bar for details · click to inspect</span>
      </div>

  `;
}


function renderWaterfallSvg(session, partitions, modules, selectedModule, timing) {
  const minStart = timing.opened;
  const startOf = p => p.startedAt;
  const endOf = p => p.finishedAt || (session.status === 'RUNNING'
    && (p.state === 'RUNNING' || p.state === 'ASSIGNED') ? timing.end : null);
  const timed = p => minStart > 0 && startOf(p) >= minStart && endOf(p) >= startOf(p);
  const allEnds = (state.sessionDetail?.partitions || []).map(endOf).filter(t => t > 0);
  const totalSpan = timing.total ?? Math.max(0, Math.max(minStart, ...allEnds, ...timing.phases.map(p => p.finish)) - minStart);

  // Group partitions by worker swimlane
  const lanes = new Map();
  for (const p of partitions.filter(timed)) {
    const laneKey = p.workerId ? JSON.stringify([p.workerId, p.workerOrigin || null]) : null;
    if (!lanes.has(laneKey)) lanes.set(laneKey, []);
    lanes.get(laneKey).push(p);
  }

  // The other shards of the build use the same workers, which explains slots and gaps that this session leaves empty.
  const spanEnd = minStart + totalSpan;
  for (const p of state.showOtherShards ? state.sessionDetail?.otherShardPartitions || [] : []) {
    const lane = lanes.get(JSON.stringify([p.workerId, p.workerOrigin || null]));
    const running = p.state === 'RUNNING' || p.state === 'ASSIGNED';
    const from = Math.max(p.startedAt, minStart);
    const to = Math.min(p.finishedAt || (running ? spanEnd : 0), spanEnd);
    if (lane && to > from) lane.push({ ...p, startedAt: from, finishedAt: to, otherShard: true });
  }

  const laneEntries = [];
  for (const parts of lanes.values()) {
    const {workerId, workerOrigin} = parts[0];
    if (!workerId) {
      laneEntries.push({ workerId, parts });
      continue;
    }
    // Attempts from before the slot was recorded have none, so theirs is inferred from overlapping intervals.
    const recorded = parts.every(part => part.workerSlot);
    const tracks = [];
    for (const part of parts.sort((a, b) => (recorded ? a.workerSlot - b.workerSlot : 0) || startOf(a) - startOf(b)
        || a.partitionId.localeCompare(b.partitionId) || a.attempt - b.attempt)) {
      const track = tracks.find(items => endOf(items[items.length - 1]) <= startOf(part)
        && (!recorded || items[0].workerSlot === part.workerSlot));
      if (track) track.push(part);
      else tracks.push([part]);
    }
    const preparations = new Map();
    for (const part of parts) {
      const prep = part.inputPreparation;
      if (!prep) continue;
      const key = prep.startedAt + '/' + prep.readyAt;
      const interval = preparations.get(key) || { ...prep, partitionCount: 0 };
      interval.partitionCount++;
      preparations.set(key, interval);
    }
    if (preparations.size) laneEntries.push({ workerId, workerOrigin, parts: [], preparations: [...preparations.values()] });
    const liveWorker = session.status === 'RUNNING' && state.workers.find(worker => worker.workerId === workerId);
    const labelSlots = recorded || tracks.length > 1 || liveWorker?.connectedSlots > 1;
    tracks.forEach((parts, index) => laneEntries.push({ workerId, workerOrigin, parts, inferred: !recorded,
      slot: recorded ? parts[0].workerSlot : labelSlots ? index + 1 : null }));
  }
  const notes = [];
  if (!partitions.length) notes.push(selectedModule ? 'No partitions recorded for this module.' : 'No partitions recorded for this session yet.');
  else if (partitions.some(p => !timed(p))) notes.push('Partitions without a recorded interval appear in the breakdown below.');
  if (laneEntries.some(lane => lane.slot)) {
    notes.push((laneEntries.some(lane => lane.slot && lane.inferred) ? 'Slot lanes are inferred from partition times. ' : '')
      + 'Bars above each other on the same worker ran at the same time.');
  }
  if (laneEntries.some(lane => lane.parts.some(p => p.otherShard))) {
    notes.push('Grey means the worker was busy with another group of this build. Click a grey bar to open that group.');
  }
  if (laneEntries.some(lane => lane.preparations)) {
    notes.push('The Inputs lane shows shared preparation. An amber underline marks each partition’s wait for those inputs.');
  }
  const labelWidth = 205;
  const chartWidth = 760;
  const svgWidth = labelWidth + chartWidth + 30;
  const rowHeight = 46;
  const idleGaps = state.showIdleGaps ? idleWorkerGaps(partitions.filter(timed), endOf) : [];
  const phaseY = idleGaps.length > 0 ? 60 : 34;
  const headerHeight = phaseY + 25;
  const svgHeight = headerHeight + laneEntries.length * rowHeight + 16;
  const timeToX = time => labelWidth + ((time - minStart) / (totalSpan || 1)) * chartWidth;
  let lastGapLabelEnd = labelWidth;

  // Fill shows the module; the outline shows the state.
  const outlineFor = st => {
    switch (st) {
      case 'FAILED': return { stroke: '#ef4444', width: 3, dash: '' };
      case 'LOST': return { stroke: '#f59e0b', width: 3, dash: '5,3' };
      case 'RUNNING':
      case 'ASSIGNED': return { stroke: '#3b82f6', width: 2, dash: '4,3' };
      default: return { stroke: 'none', width: 0, dash: '' };
    }
  };

  const ticks = totalSpan ? [0, 0.25, 0.5, 0.75, 1] : [0];

  return html`
    <div>
      ${notes.length ? html`<p class="waterfall-slot-note">${notes.join(' ')}</p>` : null}
      <div class="waterfall-scroll" data-scroll-key="waterfall" tabindex="0" aria-label="Worker partition timeline">
        <svg style="width:100%;height:auto;display:block" viewBox=${`0 0 ${svgWidth} ${svgHeight}`}>
          <defs>
            <clipPath id="waterfall-worker-label-clip">
              <rect x="14" width=${labelWidth - 84} height=${svgHeight} />
            </clipPath>
          </defs>
          <text x="14" y="20" font-size="12" fill="currentColor">Session elapsed</text>
          <text x="14" y=${phaseY + 13} font-size="12" fill="currentColor">Session phases</text>
          ${timing.phases.map(phase => {
            const width = timeToX(phase.finish) - timeToX(phase.start);
            const label = phase.label + ' · ' + formatDuration(phase.finish - phase.start);
            return html`<g role="img" aria-label=${label}><title>${label}</title>
              ${phase.label === 'Time to first assignment' ? html`<g pointer-events="none">
                <rect x=${timeToX(phase.start)} y=${headerHeight} width=${width} height=${svgHeight - headerHeight - 8} fill=${phase.color} fill-opacity="0.07" />
                <line x1=${timeToX(phase.finish)} x2=${timeToX(phase.finish)} y1=${phaseY} y2=${svgHeight - 8}
                    stroke=${phase.color} stroke-opacity="0.6" stroke-dasharray="4,4" />
              </g>` : null}
              <rect x=${timeToX(phase.start)} y=${phaseY} width=${width} height="18" rx="3" fill=${phase.color} />
              ${width > label.length * 7 ? html`<text x=${timeToX(phase.start) + 5} y=${phaseY + 13} font-size="11" fill="#101820">${label}</text>` : null}
            </g>`;
          })}
          ${ticks.map((t, tIdx) => {
            const x = labelWidth + Math.round(t * chartWidth);
            const label = formatDuration(Math.round(t * totalSpan));
            const anchor = tIdx === ticks.length - 1 ? 'end' : 'middle';
            return html`
              <g>
                <line x1=${x} y1="28" x2=${x} y2=${svgHeight - 8} stroke="#94a3b8" stroke-opacity="0.25" stroke-dasharray="3,3" />
                <text x=${x} y="20" text-anchor=${anchor} font-size="11" fill="#64748b">${label}</text>
              </g>
            `;
          })}

          ${idleGaps.length > 0 ? html`
            <text class="waterfall-gap-heading" x="14" y="45">No worker job in this session</text>
          ` : null}
          ${idleGaps.map(gap => {
            const x = timeToX(gap.start);
            const endX = timeToX(gap.end);
            const width = endX - x;
            const center = x + width / 2;
            const duration = formatDuration(gap.end - gap.start);
            const chipWidth = Math.max(32, duration.length * 6 + 12);
            const labelX = center - chipWidth / 2;
            const showLabel = labelX >= lastGapLabelEnd && labelX + chipWidth <= svgWidth - 8;
            if (showLabel) {
              lastGapLabelEnd = labelX + chipWidth + 6;
            }
            const tooltip = `No worker job in this session · ${gap.from} → ${gap.to} · ${duration}`;
            return html`
              <g class="waterfall-idle-gap" role="img" aria-label=${tooltip}>
                <title>${tooltip}</title>
                <rect class="waterfall-gap-band" x=${x} y="52" width=${width} height=${svgHeight - 60} />
                <path class="waterfall-gap-edges" d=${`M ${x} ${svgHeight - 8} V 52 H ${endX} V ${svgHeight - 8}`} />
                ${showLabel ? html`
                  <rect class="waterfall-gap-chip" x=${labelX} y="32" width=${chipWidth} height="17" rx="8.5" />
                  <text class="waterfall-gap-duration" x=${center} y="44" text-anchor="middle">${duration}</text>
                ` : null}
              </g>
            `;
          })}

          ${laneEntries.map(({ workerId, workerOrigin, parts: laneParts, slot, preparations }, idx) => {
            const y = headerHeight + idx * rowHeight;
            const workerLabel = workerId || 'Unassigned';
            const first = idx === 0 || laneEntries[idx - 1].workerId !== workerId || laneEntries[idx - 1].workerOrigin !== workerOrigin;
            const slotLabel = preparations ? 'Inputs' : slot ? `Slot ${slot}` : '';
            const laneLabel = [workerLabel, slotLabel, workerId ? 'Worker origin · ' + originLabel([workerOrigin]) : ''].filter(Boolean).join(' · ');
            return html`
              <g>
                <rect x="4" y=${y + 3} width=${svgWidth - 8} height=${rowHeight - 6} rx="6" fill="#94a3b8" fill-opacity="0.07" pointer-events="none" />
                <g class="waterfall-worker-label" role="img" tabindex="0" aria-label=${laneLabel} ...${originHint(laneLabel)}>
                  ${workerId && (first || !slotLabel) ? originIcon(originLabel([workerOrigin]), 12, y + 13) : null}
                  ${first || !slotLabel ? html`<text x=${workerId ? 34 : 14} y=${y + 26} font-size="12" font-weight="600" fill="currentColor"
                    clip-path="url(#waterfall-worker-label-clip)">${fitWorkerLaneLabel(workerLabel)}</text>` : null}
                  ${slotLabel ? html`
                    <rect class="waterfall-slot-chip" x=${labelWidth - 65} y=${y + 12} width="55" height="22" rx="7" />
                    <text class="waterfall-slot-label" x=${labelWidth - 37} y=${y + 27} text-anchor="middle">${slotLabel}</text>
                  ` : null}
                </g>
                ${(preparations || []).map(prep => {
                  const duration = formatDuration(prep.readyAt - prep.startedAt);
                  const label = `Shared input preparation · ${workerLabel} · ${duration} · ${prep.partitionCount} partition(s)`;
                  return html`<g role="img" aria-label=${label}><title>${label}</title>
                    <rect x=${timeToX(prep.startedAt)} y=${y + 14} width=${Math.max(2, timeToX(prep.readyAt) - timeToX(prep.startedAt))} height="16" rx="3" fill="#f59e0b" />
                    <text x=${timeToX(prep.readyAt) + 6} y=${y + 26} font-size="11" fill="currentColor">${duration}</text>
                  </g>`;
                })}
                ${laneParts.filter(p => p.otherShard).map(p => {
                  const x = timeToX(p.startedAt);
                  const width = timeToX(p.finishedAt) - x;
                  const shownLabel = fitBarLabel(`Busy: ${p.projectName}`, width);
                  const tooltip = `Busy with another group: ${p.projectName} · ${p.moduleName || 'default'}\n${laneLabel} · ${p.state}`;
                  return html`
                    <g class="waterfall-bar waterfall-other-shard" role="img" aria-label=${tooltip}
                        onClick=${() => loadSessionDetail(p.sessionId)}>
                      <title>${tooltip}</title>
                      <rect x=${x} y=${y + 8} width=${width} height=${rowHeight - 16} rx="6" />
                      ${shownLabel ? html`<text x=${x + 8} y=${y + 26} font-size="11" pointer-events="none">${shownLabel}</text>` : null}
                    </g>
                  `;
                })}
                ${laneParts.filter(p => !p.otherShard).map(p => {
                  const pStart = startOf(p);
                  const pEnd = endOf(p);
                  const x = timeToX(pStart);
                  const width = Math.max(0, timeToX(pEnd) - x);
                  const barLabel = `${p.partitionId} ${p.attempt > 1 ? `(#${p.attempt})` : p.state === 'LOST' ? `(LOST #${p.attempt || 1})` : ''}`.trim();
                  const shownLabel = fitBarLabel(barLabel, width);
                  const outline = outlineFor(p.state);
                  const tooltip = [
                    `${p.moduleName || 'default'} · ${p.partitionId}${p.attempt > 1 ? ` (attempt ${p.attempt})` : ''}`,
                    `${laneLabel} · ${p.state}`,
                    `${(p.workUnits || []).length} work unit(s) · ${formatDuration(Math.max(0, pEnd - pStart))}`,
                    p.inputPreparation ? `Shared input wait ${formatDuration(p.inputPreparation.waitMs)}` : null,
                    p.timing?.executionMs != null ? `Test execution ${formatDuration(p.timing.executionMs)}` : null,
                    p.timing?.reusedJvm === true ? 'Reused worker JVM' : p.timing?.reusedJvm === false ? 'Isolated executor' : null,
                    p.errorMessage ? `Error: ${p.errorMessage}` : null
                  ].filter(Boolean).join('\n');
                  return html`
                    <g class="waterfall-bar" onClick=${() => { openPartition(p); }}>
                      <title>${tooltip}</title>
                      <rect x=${x} y=${y + 8} width=${width} height=${rowHeight - 16} rx="6"
                        fill=${moduleColor(modules, p.moduleName)}
                        fill-opacity=${p.state === 'RUNNING' || p.state === 'ASSIGNED' ? 0.55 : 1}
                        stroke=${outline.stroke} stroke-width=${outline.width} stroke-dasharray=${outline.dash} />
                      ${p.inputPreparation?.waitMs > 0 ? html`
                        <line stroke="#f59e0b" stroke-width="3" pointer-events="none"
                          x1=${timeToX(Math.max(pStart, Math.min(pEnd, p.inputPreparation.readyAt - p.inputPreparation.waitMs)))}
                          x2=${timeToX(Math.max(pStart, Math.min(pEnd, p.inputPreparation.readyAt)))}
                          y1=${y + rowHeight - 9} y2=${y + rowHeight - 9} />
                      ` : null}
                      ${width === 0 ? html`
                        <line x1=${x} x2=${x} y1=${y + 8} y2=${y + rowHeight - 8}
                          stroke=${outline.width > 0 ? outline.stroke : moduleColor(modules, p.moduleName)} />
                      ` : null}
                      ${shownLabel ? html`<text
                        x=${x + 8}
                        y=${y + 26}
                        font-size="11"
                        font-weight="700"
                        fill="#ffffff"
                        pointer-events="none"
                      >${shownLabel}</text>` : null}
                    </g>
                  `;
                })}
              </g>
            `;
          })}
        </svg>
      </div>
    </div>
  `;
}

function collectPartitionFailures(partitions) {
  const latestById = new Map();
  for (const p of partitions) {
    const prev = latestById.get(p.partitionId);
    if (!prev || (p.attempt || 1) >= (prev.attempt || 1)) {
      latestById.set(p.partitionId, p);
    }
  }
  const out = [];
  for (const p of latestById.values()) {
    if (p.state === 'FAILED' || p.state === 'LOST') {
      out.push(p);
    }
  }
  return out;
}

function countTestExecutions(tests) {
  const local = new Set();
  const workers = new Set();
  for (const t of tests) (t.partitionId === 'local' ? local : workers).add(testIdentity(t));
  return { local: local.size, workers: workers.size };
}

const workspaceChangeLabels = {
  ADDED: 'Added', MODIFIED: 'Modified', DELETED: 'Deleted', RENAMED: 'Renamed',
  COPIED: 'Copied', TYPE_CHANGED: 'Type changed', CONFLICTED: 'Conflicted', UNKNOWN: 'File recorded'
};

function renderWorkspaceChanges(sessionId, changes) {
  const anyDetails = changes.some(change => (change.kind && change.kind !== 'UNKNOWN') || change.patch);
  return html`
    <section class="card workspace-changes">
      <div class="card-header">
        <div>
          <h2 class="card-title">Git Changed Workspace Files (${changes.length})</h2>
          <p class="workspace-changes-caption">
            ${anyDetails ? 'Snapshot taken when this session started.' : changes.length ? 'This session recorded file paths only.' : ''}
          </p>
        </div>
      </div>
      <div class="card-body">
        ${changes.length ? html`
          <ul class="workspace-change-list">
            ${changes.map((change, index) => {
              const path = change.path;
              const separator = path.lastIndexOf('/');
              const filename = path.slice(separator + 1);
              const directory = path.slice(0, separator + 1);
              const kind = Object.hasOwn(workspaceChangeLabels, change.kind) ? change.kind : 'UNKNOWN';
              const expanded = state.expandedWorkspaceChange?.sessionId === sessionId
                && state.expandedWorkspaceChange.path === path;
              const hasCounts = Number.isInteger(change.additions) && Number.isInteger(change.deletions);
              const diffId = `workspace-diff-${index}`;
              const heading = html`
                <span class="workspace-file">
                  <span class="mono workspace-file-name">${filename}</span>
                  ${directory ? html`<span class="mono workspace-file-directory">${directory}</span>` : null}
                  ${change.previousPath ? html`<span class="mono workspace-file-directory">From ${change.previousPath}</span>` : null}
                </span>
                <span class=${`workspace-change-kind ${kind.toLowerCase()}`}>${workspaceChangeLabels[kind]}</span>
                ${hasCounts ? html`
                  <span class="mono workspace-change-counts" aria-label=${`${change.additions} additions, ${change.deletions} deletions`}>
                    <span class="workspace-added">+${change.additions}</span>
                    <span class="workspace-deleted">−${change.deletions}</span>
                  </span>
                ` : null}
              `;
              return html`
                <li class="workspace-change-item">
                  ${change.patch ? html`
                    <button type="button" class="workspace-change-row workspace-change-trigger"
                        data-focus-id=${`workspace-file-${index}`} aria-expanded=${String(expanded)} aria-controls=${diffId}
                        onClick=${() => {
                          state.expandedWorkspaceChange = expanded ? null : { sessionId, path };
                          renderApp();
                        }}>
                      ${heading}<span class="workspace-change-toggle" aria-hidden="true">${expanded ? '▾' : '›'}</span>
                    </button>
                    <div id=${diffId} hidden=${!expanded}>
                      ${expanded ? html`
                        <pre class="workspace-diff mono" data-scroll-key=${`diff-${path}`} tabindex="0" aria-label=${`Git diff for ${path}`}>${change.patch
                          .split('\n').filter((line, i, lines) => line || i !== lines.length - 1)
                          .map(line => {
                            let style = '';
                            if (line.startsWith('@@')) style = 'workspace-diff-hunk';
                            else if (/^\+(?!\+\+)/.test(line)) style = 'workspace-diff-add';
                            else if (/^-(?!--)/.test(line)) style = 'workspace-diff-delete';
                            return html`<span class=${style}>${line || ' '}</span>`;
                          })}</pre>
                        ${change.patchTruncated ? html`<p class="workspace-diff-note">Preview truncated.</p>` : null}
                      ` : null}
                    </div>
                  ` : html`<div class="workspace-change-row">${heading}
                    ${kind !== 'UNKNOWN' ? html`<span class="workspace-change-unavailable">No preview captured</span>` : null}
                  </div>`}
                </li>
              `;
            })}
          </ul>
        ` : html`<div class="empty-state">Clean workspace — no modified files recorded.</div>`}
      </div>
    </section>
  `;
}

let partitionFilters;
function renderPartitionBreakdown(sessionId, partitions) {
  const filters = partitionFilters;
  const query = filters.query.trim().toLowerCase();
  const contains = value => value?.toLowerCase().includes(query);
  const filtered = partitions.filter(p => (!filters.state || filters.state === p.state)
    && (!query || [p.partitionId, p.workerId, p.moduleName, p.errorMessage].some(contains)
      || p.workUnits?.some(u => [u.key, u.className, u.methodName, u.dynamicSourceName].some(contains))));
  const now = Date.now();
  const elapsed = p => p.startedAt > 0 && (p.finishedAt > 0 || p.state === 'RUNNING')
    ? Math.max(0, (p.finishedAt > 0 ? p.finishedAt : now) - p.startedAt) : -1;
  if (filters.sort === 'duration') filtered.sort((a, b) => elapsed(b) - elapsed(a));
  if (filters.sort === 'units') filtered.sort((a, b) => (b.workUnits?.length || 0) - (a.workUnits?.length || 0));
  if (filters.sort === 'attempt') filtered.sort((a, b) => b.attempt - a.attempt);
  const page = paginate('partitions', filtered, 25, JSON.stringify([sessionId, query, filters.state, filters.sort, filters.module]));
  // Keep the input and waterfall mounted while the user types.
  function update(key, value) {
    filters[key] = value;
    const current = document.querySelector('.partition-breakdown');
    const next = renderPartitionBreakdown(sessionId, partitions);
    for (const selector of ['[role=status]', 'tbody']) {
      current.querySelector(selector).replaceWith(next.querySelector(selector));
    }
    current.querySelector('.pager')?.remove();
    const pager = next.querySelector('.pager');
    if (pager) current.append(pager);
  }
  return html`
    <section class="card partition-breakdown">
      <div class="card-header">
        <h2 class="card-title">Partition Breakdown</h2>
        <span role="status">${filtered.length} of ${partitions.length}${filters.module ? ` · ${filters.module}` : ''}</span>
      </div>
      <div class="toolbar partition-controls">
        <input class="search-input" type="search" data-focus-id="partition-search"
            aria-label="Search partitions by ID, worker, module, work unit, or error"
            placeholder="Search partitions…" value=${filters.query}
            onInput=${e => update('query', e.target.value)} />
        <label>State <select data-focus-id="partition-state" value=${filters.state}
            onChange=${e => update('state', e.target.value)}>
          <option value="">All states</option>
          ${['PENDING', 'ASSIGNED', 'RUNNING', 'COMPLETED', 'FAILED', 'LOST'].map(st => html`<option value=${st}>${st}</option>`)}
        </select></label>
        <label>Sort <select data-focus-id="partition-sort" value=${filters.sort}
            onChange=${e => update('sort', e.target.value)}>
          <option value="">Session order</option>
          <option value="duration">Longest elapsed</option>
          <option value="units">Most work units</option>
          <option value="attempt">Highest attempt</option>
        </select></label>
      </div>
      <div class="table-wrap" data-scroll-key="partitions">
        <table>
          <thead>
            <tr>
              <th>Partition</th>
              <th>Worker</th>
              <th>State</th>
              <th>Attempt</th>
              <th>Work Units</th>
              <th>Capabilities & Resources</th>
              <th>Duration</th>
            </tr>
          </thead>
          <tbody>
            ${page.items.map(p => {
              const duration = elapsed(p);
              const dur = duration >= 0 ? formatDuration(duration) + (p.state === 'RUNNING' ? ' elapsed' : '')
                : p.estimatedDurationMs > 0 ? 'Est. ' + formatDuration(p.estimatedDurationMs) : '—';
              const caps = visibleCapabilities(p.requiredCapabilities);
              const inCount = (p.inputPaths || []).length;
              const outCount = (p.producedOutputs || []).length || (p.outputPaths || []).length;
              return html`
                <tr class="clickable-row" onClick=${() => { openPartition(p); }}>
                  <td>
                    <button type="button" class="partition-link mono" onClick=${e => {
                      e.stopPropagation(); openPartition(p);
                    }}>${p.partitionId}</button>
                    ${p.moduleName ? html`<div class="mono" style="font-size:11px;color:var(--text-muted)">${p.moduleName}</div>` : null}
                  </td>
                  <td class="mono">${p.workerId ? originIndicator([p.workerOrigin], 'Assignment origin', true) : null} ${p.workerId || 'pending'}</td>
                  <td>
                    ${statusBadge(p.state)}
                    ${p.errorMessage ? html`<div style="font-size:11px;color:var(--rose-text);margin-top:3px;max-width:260px">${p.errorMessage}</div>` : null}
                  </td>
                  <td class="mono">#${p.attempt}</td>
                  <td>${(p.workUnits || []).length} units</td>
                  <td>
                    ${caps.length === 0 && inCount === 0 && outCount === 0
                      ? html`<span style="color:var(--text-muted)">default</span>`
                      : html`
                          ${caps.map(([k, v]) => html`<span class="tag mono">${k}=${v}</span>`)}
                          ${inCount > 0 ? html`<span class="tag tag-resource mono">${inCount} input(s)</span>` : null}
                          ${outCount > 0 ? html`<span class="tag tag-resource mono">${outCount} output(s)</span>` : null}
                        `}
                  </td>
                  <td class="mono">${dur}</td>
                </tr>
              `;
            })}
            ${!filtered.length ? html`<tr><td colspan="7" class="empty-state">${partitions.length ? 'No matching partitions.' : 'No partitions yet.'}</td></tr>` : null}
          </tbody>
        </table>
      </div>
      ${page.controls}
    </section>
  `;
}

function renderSessionDetail() {
  if (!state.sessionDetail?.session || state.sessionDetail.session.sessionId !== state.selectedSessionId) {
    const sessionId = state.selectedSessionId;
    const message = sessionId
      ? (state.sessionDetailError?.sessionId === sessionId ? state.sessionDetailError.message : 'Loading build session…')
      : 'Select a build session from Overview or Build Sessions to inspect its waterfall timeline.';
    return html`<div class="card"><div class="empty-state" role="status">${message}</div></div>`;
  }

  const { session, changedFiles = [], workspaceChanges, partitions = [], tests = [] } = state.sessionDetail;
  if (partitionFilters?.sessionId !== session.sessionId) {
    partitionFilters = { sessionId: session.sessionId, module: '', moduleQuery: '', query: '', state: '', sort: '' };
  }
  const selectedModule = partitionFilters.module;
  const modules = state.detailTab === 'waterfall' ? moduleOrder(session, partitions) : [];
  const hasOtherShards = (state.sessionDetail?.otherShardPartitions || [])
    .some(other => partitions.some(p => p.workerId === other.workerId));
  const waterfallPartitions = selectedModule
    ? partitions.filter(p => (p.moduleName || 'default') === selectedModule)
    : partitions;
  const fileChanges = workspaceChanges?.length ? workspaceChanges : changedFiles.map(path => ({ path }));
  const failures = countedResults(tests).filter(t => t.status === 'FAILED');
  const partitionFailures = collectPartitionFailures(partitions);
  const totalFailureItems = failures.length + partitionFailures.length;
  const flakyRecoveredCount = new Set(tests.filter(t => t.flaky && t.status === 'PASSED').map(testIdentity)).size;
  const cachePct = session.totalBlobs > 0 ? Math.round((session.cachedBlobs / session.totalBlobs) * 100) : 0;
  const timing = sessionTiming(session, partitions, state.sessionDetail.firstSubmittedAt);
  const displayTime = (value, live) => value === null ? '—' : (live ? 'Live · ' : '') + formatDuration(value);
  const wallValue = displayTime(timing.total, session.status === 'RUNNING');

  const executionCounts = countTestExecutions(tests);
  const localCount = executionCounts.local;
  const localOnly = localCount > 0 && state.localTestsSession === session.sessionId;
  const testFilterPills = ['ALL', 'FAILED', 'FLAKY', 'PASSED', 'SKIPPED'];
  const tq = state.testQuery.trim().toLowerCase();
  const filteredTests = tests.filter(t => {
    if (localOnly && t.partitionId !== 'local') return false;
    if (state.testStatusFilter === 'FLAKY' && !t.flaky) return false;
    if (state.testStatusFilter !== 'ALL' && state.testStatusFilter !== 'FLAKY' && t.status !== state.testStatusFilter) return false;
    if (!tq) return true;
    return (t.className || '').toLowerCase().includes(tq)
      || (t.testName || '').toLowerCase().includes(tq)
      || (t.workerId || '').toLowerCase().includes(tq)
      || (t.partitionId || '').toLowerCase().includes(tq)
      || (t.endpoints || []).some(ep => ep.toLowerCase().includes(tq));
  });

  return html`
    <div>
      <div class="page-header">
        <div>
          <div style="margin-bottom:6px">
            <button class="btn btn-sm" onClick=${() => setView('sessions')}>← All Sessions</button>
          </div>
          <h1 class="page-title">
            <span class="mono">${session.sessionId}</span>
            ${statusBadge(session.status)}
            ${renderSpeedupBadge(session, true)}
            ${submissionButton([session])}
          </h1>
          <p class="page-subtitle">
            Project <strong>${session.projectName || 'unnamed project'}</strong>
            ${Array.isArray(session.modules) && session.modules.length > 0 ? html` · <span class="session-modules" title=${session.modules.join('\n')}>${modulesLabel(session)}</span>` : null}${' '}· Branch <strong class="mono">${gitLabel(session.gitBranch)}</strong> · Commit <code class="mono">${gitLabel(session.gitCommit)}</code> · Started ${formatAgo(session.startedAt)}
          </p>
        </div>

        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
          ${permissions().manage && session.status === 'RUNNING' ? html`
            <button
              class="btn btn-danger"
              onClick=${() => handleAbortSession(session.sessionId)}
              title="Cancel active worker partitions and abort this build session"
            >✕ Abort Session</button>
          ` : null}
          <button class="btn picker-trigger" type="button" aria-haspopup="dialog" data-focus-id="session-switcher"
              onClick=${() => openPicker({
                trigger: 'session-switcher', title: 'Switch session', prompt: 'Search recent sessions',
                selected: session.sessionId, recentLimit: 8,
                options: [...state.sessions].sort((a, b) => b.startedAt - a.startedAt).map(s => ({
                  key: s.sessionId, label: s.projectName || s.sessionId, status: s.status,
                  detail: [gitLabel(s.gitBranch), s.startedAt && new Date(s.startedAt).toLocaleString(), s.sessionId].filter(Boolean).join(' · '),
                  commit: gitLabel(s.gitCommit)
                })),
                onSelect: id => loadSessionDetail(id)
              })}>Switch session</button>
        </div>
      </div>

      ${session.failureReason && (session.status === 'FAILED' || session.status === 'ABORTED') ? html`
        <div
          class=${`alert-banner session-failure-banner ${session.status === 'FAILED' ? 'alert-banner-rose' : 'alert-banner-amber'}`}
          role="alert"
        >
          <div class="session-failure-title">${session.status === 'FAILED' ? 'Why this session failed' : 'Why this session was aborted'}</div>
          <pre class="session-failure-reason" data-scroll-key="failure-reason">${session.failureReason}</pre>
        </div>
      ` : null}

      <div class="kpi-grid">
        <div class="kpi-card accent-emerald">
          <div class="kpi-label">Passed Tests</div>
          <div class="kpi-value">${session.passedTests}</div>
          <div class="kpi-meta">of ${session.totalTests} total tests</div>
        </div>
        <div class="kpi-card accent-blue">
          <div class="kpi-label">Distinct tests by location</div>
          <div class="execution-counts">
            <span><strong>${localCount.toLocaleString()}</strong> local (Maven host)</span>
            <span><strong>${executionCounts.workers.toLocaleString()}</strong> on workers</span>
          </div>
        </div>
        <div class="kpi-card accent-rose">
          <div class="kpi-label">Failed Tests</div>
          <div class="kpi-value">${session.failedTests}</div>
          <div class="kpi-meta">${session.skippedTests} skipped${partitionFailures.length > 0 ? ` · ${partitionFailures.length} failed partition(s)` : ''}</div>
        </div>
        <div class="kpi-card accent-amber">
          <div class="kpi-label">Flaky Recovered</div>
          <div class="kpi-value">${flakyRecoveredCount}</div>
          <div class="kpi-meta">Passed after a retry or rerun</div>
        </div>
        <div class="kpi-card accent-blue">
          <div class="kpi-label">Total session time</div>
          <div class="kpi-value">${wallValue}</div>
          <div class="kpi-meta">Serial sum: ${formatDuration(session.serialDurationMs)}</div>
        </div>
        <div class="kpi-card">
          <div class="kpi-label">Blob Cache Hit</div>
          <div class="kpi-value">${cachePct}%</div>
          <div class="kpi-meta">${session.cachedBlobs}/${session.totalBlobs} blobs cached</div>
        </div>
      </div>

      <div class="subtabs" data-scroll-key="detail-tabs">
        <button class=${`subtab-btn ${state.detailTab === 'waterfall' ? 'active' : ''}`} onClick=${() => setView('session-detail', 'waterfall')}>
          Waterfall & Partitions (${partitions.length})
        </button>
        <button class=${`subtab-btn ${state.detailTab === 'tests' ? 'active' : ''}`} onClick=${() => setView('session-detail', 'tests')}>
          Test Executions (${tests.length})
        </button>
        <button class=${`subtab-btn ${state.detailTab === 'failures' ? 'active' : ''}`} onClick=${() => setView('session-detail', 'failures')}>
          Failing Tests (${totalFailureItems})
        </button>
        <button class=${`subtab-btn ${state.detailTab === 'files' ? 'active' : ''}`} onClick=${() => setView('session-detail', 'files')}>
          Changed Files (${fileChanges.length})
        </button>
      </div>

      ${state.detailTab === 'waterfall' ? html`
        <div>
          <div class=${`card ${state.waterfallExpanded ? 'waterfall-expanded' : ''}`}
              role=${state.waterfallExpanded ? 'dialog' : undefined}
              aria-modal=${state.waterfallExpanded ? 'true' : undefined}
              aria-labelledby="waterfall-heading">
            <div class="card-header">
              <h2 class="card-title" id="waterfall-heading">Worker Swimlane Gantt Waterfall</h2>
              <button class="btn btn-sm" data-focus-id="waterfall-toggle"
                  aria-expanded=${String(state.waterfallExpanded)} aria-controls="worker-waterfall"
                  onClick=${toggleWaterfall}>${state.waterfallExpanded ? 'Collapse waterfall' : 'Expand waterfall'}</button>
            </div>
            <div class="card-body" id="worker-waterfall" data-scroll-key="expanded-waterfall">
              ${localCount > 0 ? html`<div class="local-results-row">
                <div class="local-results-summary">
                  <h3>Local execution</h3>
                  <p><strong>${localCount.toLocaleString()}</strong> test${localCount === 1 ? '' : 's'} run on the Maven host</p>
                </div>
                <button class="btn local-results-link" type="button" data-focus-id="view-local-results" onClick=${() => {
                  state.localTestsSession = session.sessionId;
                  state.testQuery = '';
                  state.testStatusFilter = 'ALL';
                  setView('session-detail', 'tests');
                }}>View local results <span aria-hidden="true">→</span></button>
              </div>` : null}
              <div class="session-timing">
                <span>Total session time <strong>${displayTime(timing.total, session.status === 'RUNNING')}</strong></span>
                <span>Time to first assignment <strong>${displayTime(timing.wait, timing.waiting)}</strong></span>
                <span>Partition execution time <strong>${displayTime(timing.execution, timing.running)}</strong></span>
              </div>
              ${renderModuleLegend(modules, partitionFilters, timing.wait !== null, hasOtherShards && state.showOtherShards)}
              <label class="waterfall-toggle">
                <input type="checkbox" data-focus-id="waterfall-idle-gaps" checked=${state.showIdleGaps}
                    onChange=${event => {
                      state.showIdleGaps = event.target.checked;
                      renderApp();
                    }} />
                Show when this session has no worker job
              </label>
              ${hasOtherShards ? html`<label class="waterfall-toggle">
                <input type="checkbox" data-focus-id="waterfall-other-shards" checked=${state.showOtherShards}
                    onChange=${event => {
                      state.showOtherShards = event.target.checked;
                      renderApp();
                    }} />
                Show when workers were busy with other groups
              </label>` : null}
              ${timing.opened > 0 ? renderWaterfallSvg(session, waterfallPartitions, modules, selectedModule, timing) : html`<p>Session opening time unavailable.</p>`}
            </div>
          </div>

          ${renderPartitionBreakdown(session.sessionId, waterfallPartitions)}
        </div>
      ` : null}

      ${state.detailTab === 'tests' ? html`
        <div>
          <div class="toolbar">
            <input
              class="search-input explorer-search"
              data-focus-id="detail-tests-search"
              type="search"
              aria-label="Search tests by class, method, worker, or partition"
              placeholder="Search tests, workers, or partitions"
              value=${state.testQuery}
              onInput=${e => { state.testQuery = e.target.value; renderApp(); }}
            />
            <div class="pill-group">
              ${localCount > 0 ? html`<button class=${'filter-pill' + (localOnly ? ' active' : '')}
                aria-pressed=${String(localOnly)} data-focus-id="test-local-only" onClick=${() => {
                  state.localTestsSession = localOnly ? null : session.sessionId;
                  renderApp();
                }}>Maven host (${localCount})</button>` : null}
              ${testFilterPills.map(st => html`
                <button
                  class=${`filter-pill ${state.testStatusFilter === st ? 'active' : ''}`}
                  aria-pressed=${String(state.testStatusFilter === st)} data-focus-id=${`test-status-${st}`}
                  onClick=${() => { state.testStatusFilter = st; renderApp(); }}
                >${st}</button>
              `)}
            </div>
          </div>

          <div class="card">
            ${filteredTests.length === 0
              ? html`<div class="empty-state">No test executions match the active filter.</div>`
              : html`
                <div class="table-wrap" data-scroll-key="tests">
                  <table>
                    <thead>
                      <tr>
                        <th>Status</th>
                        <th>Test Case</th>
                        <th>Worker / Partition</th>
                        <th>Attempt</th>
                        <th>Duration</th>
                      </tr>
                    </thead>
                    <tbody>
                      ${paginate('tests', filteredTests, 50, `${state.selectedSessionId}|${state.testStatusFilter}|${localOnly}|${tq}`).items.map(t => html`
                        <tr class="clickable-row" onClick=${() => openTestExecution(t)}>
                          <td>
                            ${statusBadge(t.status)}
                            ${t.flaky ? html` <span class="badge badge-flaky">FLAKY ${runLabel(t)}</span>` : null}
                            ${t.status === 'FAILED' && hasCapturedLog(session.sessionId, t.id) ? html` <button
                                class="log-indicator" type="button" title="Output saved. View logs"
                                aria-label=${`View logs of ${shortClass(t.className)}#${t.testName}`}
                                onClick=${e => { e.stopPropagation(); openTestExecution(t, 'logs'); }}>${logIcon()}</button>` : null}
                          </td>
                          <td>
                            <div style="font-weight:700">${t.testName}</div>
                            <div class="mono" style="font-size:11.5px;color:var(--text-muted)">${t.className}</div>
                          </td>
                          <td>
                            <div class="mono" style="font-size:12px">${t.partitionId === 'local' ? 'Maven host' : t.workerId || '—'}</div>
                            <div class="mono" style="font-size:11px;color:var(--text-muted)">${t.partitionId || '—'}</div>
                          </td>
                          <td class="mono">${runLabel(t)}</td>
                          <td class="mono">${formatDuration(t.durationMs)}</td>
                        </tr>
                      `)}
                    </tbody>
                  </table>
                </div>
                ${paginate('tests', filteredTests, 50, `${state.selectedSessionId}|${state.testStatusFilter}|${localOnly}|${tq}`).controls}
              `}
          </div>
        </div>
      ` : null}

      ${state.detailTab === 'failures' ? html`
        <div>
          ${totalFailureItems === 0
            ? html`<div class="card"><div class="empty-state">Zero failing tests or partitions in this build session.</div></div>`
            : html`
                ${partitionFailures.map(p => html`
                  <div class="failure-card">
                    <div class="failure-card-header">
                      <div>
                        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                          ${statusBadge(p.state)}
                          <strong class="mono" style="font-size:15px">Partition ${p.partitionId} (attempt #${p.attempt})</strong>
                          <span class="mono" style="font-size:12px;color:var(--text-muted)">on ${p.workerId || 'unassigned'} · ${(p.workUnits || []).length} work unit(s)</span>
                        </div>
                        <div style="margin-top:6px;font-weight:600;color:var(--rose-text)">
                          ${p.errorMessage || `Partition ended in ${p.state} state without completing all work units.`}
                        </div>
                      </div>
                      <button class="btn btn-sm" onClick=${() => { openPartition(p); }}>Inspect Partition</button>
                    </div>
                  </div>
                `)}
                ${failures.map(f => html`
                  <div class="failure-card">
                    <div class="failure-card-header">
                      <div>
                        <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                          ${statusBadge('FAILED')}
                          <strong style="font-size:15px">${shortClass(f.className)}#${f.testName}</strong>
                          <span class="mono" style="font-size:12px;color:var(--text-muted)">on ${f.workerId} (${f.partitionId} ${runLabel(f)}) · ${formatDuration(f.durationMs)}</span>
                        </div>
                        <div style="margin-top:6px;font-weight:600;color:var(--rose-text)">${f.errorMessage || 'Assertion / validation failure'}</div>
                      </div>
                      <div class="failure-card-actions">
                        <button
                          class="btn btn-sm"
                          onClick=${() => {
                            if (navigator.clipboard && (f.stackTrace || f.errorMessage)) {
                              navigator.clipboard.writeText(f.stackTrace || f.errorMessage);
                              showToast('Copied stack trace to clipboard');
                            }
                          }}
                        >Copy Trace</button>
                        <button class="btn btn-sm" type="button" onClick=${() => openTestExecution(f, 'logs')}>View logs</button>
                      </div>
                    </div>
                    <pre class="stacktrace-box" data-scroll-key=${`trace-${f.id}`}>${f.stackTrace || f.errorMessage || 'No stack trace captured.'}</pre>
                  </div>
                `)}
              `}
        </div>
      ` : null}

      ${state.detailTab === 'files' ? renderWorkspaceChanges(session.sessionId, fileChanges) : null}
    </div>
  `;
}

function formatBytes(bytes) {
  if (typeof bytes !== 'number' || !Number.isFinite(bytes) || bytes < 0) return 'N/A';
  const units = ['B', 'KB', 'MB', 'GB', 'TB'];
  let value = bytes;
  let unit = 0;
  while (value >= 1024 && unit < units.length - 1) {
    value /= 1024;
    unit++;
  }
  return unit === 0 ? `${Math.round(value)} B` : `${value.toFixed(1)} ${units[unit]}`;
}

/** An OFFLINE worker keeps its last reported cache stats, but no longer counts as low on disk. */
function isLowDisk(w) {
  return !!(w && w.state !== 'OFFLINE' && w.cacheStats && w.cacheStats.lowDiskSpace);
}

/** Usable disk as a percentage of the buffer, clamped to 0–100. No buffer shows full; unknown usable space shows empty. */
function cacheDiskPercent(cacheStats) {
  const buffer = Number(cacheStats.freeSpaceBufferBytes);
  const usable = Number(cacheStats.usableDiskBytes);
  if (!Number.isFinite(buffer) || buffer <= 0) return 100;
  if (!Number.isFinite(usable) || usable < 0) return 0;
  return Math.max(0, Math.min(100, Math.round((usable / buffer) * 100)));
}

function renderWorkerCacheTelemetry(w) {
  const c = w.cacheStats;
  if (!c) {
    return html`<div class="worker-cache-panel worker-cache-empty">Local file cache: no telemetry reported</div>`;
  }
  const lowDisk = isLowDisk(w);
  const pct = cacheDiskPercent(c);
  const usableLabel = Number(c.usableDiskBytes) < 0 || !Number.isFinite(Number(c.usableDiskBytes))
    ? 'N/A'
    : formatBytes(Number(c.usableDiskBytes));
  const bufferLabel = Number(c.freeSpaceBufferBytes) > 0 ? formatBytes(Number(c.freeSpaceBufferBytes)) : 'none';
  return html`
    <div class=${`worker-cache-panel ${lowDisk ? 'low-disk' : ''}`}>
      <div class="worker-cache-head">
        <span class="worker-cache-title">Local File Cache</span>
        <span>
          <span class=${`badge ${c.cleanupEnabled ? 'badge-idle' : 'badge-offline'}`}>${c.cleanupEnabled ? 'AUTO LRU' : 'NO CLEANUP'}</span>
          ${lowDisk ? html` <span class="badge badge-failed">LOW DISK</span>` : null}
        </span>
      </div>
      <div class="worker-cache-row">
        <strong>${formatBytes(c.cachedBytes)}</strong> in ${Number(c.blobCount) || 0} blobs
        · evicted <strong>${Number(c.evictedBlobsTotal) || 0}</strong>
      </div>
      <div class="worker-cache-bar" title=${`Usable disk ${usableLabel} vs buffer ${bufferLabel}`}>
        <div class=${`worker-cache-bar-fill ${lowDisk ? 'low-disk' : ''}`} style=${`width:${pct}%`}></div>
      </div>
      <div class="worker-cache-row worker-cache-muted">Usable disk ${usableLabel} · buffer ${bufferLabel}</div>
    </div>
  `;
}

function warningList(worker) {
  return worker.state === 'OFFLINE' ? [] : (worker.warnings || []);
}

function compactElapsed(ms) {
  const seconds = Math.max(0, Math.floor(ms / 1000));
  if (seconds >= 86400) return `${Math.floor(seconds / 86400)}d ${Math.floor(seconds % 86400 / 3600)}h`;
  if (seconds >= 3600) return `${Math.floor(seconds / 3600)}h ${Math.floor(seconds % 3600 / 60)}m`;
  if (seconds >= 60) return `${Math.floor(seconds / 60)}m ${seconds % 60}s`;
  return `${seconds}s`;
}

function renderWorkerStatus(worker, now) {
  const statusSince = worker.stateUpdatedAt || worker.lastHeartbeatAt || now;
  if (worker.state === 'IDLE') {
    return `Idle for ${compactElapsed(now - statusSince)} · Waiting for test execution requests`;
  }
  if (worker.state === 'BUSY' || worker.activePartitionId || worker.activeTestDisplay) {
    return `Executing ${worker.activeTestDisplay || worker.activePartitionId || 'tests'}`;
  }
  return formatAgo(statusSince);
}

const WORKER_WARNINGS = {
  POOL_CAPABILITY_MISMATCH: 'Worker no longer meets pool capabilities',
  POOL_DELETED: 'Worker pool was deleted',
  KEY_REVOKED: 'Registration key was revoked'
};

function renderWorkerWarning(warning, now) {
  const remaining = warning.disconnectAt - now;
  const deadline = warning.disconnectAt > 0
    ? (remaining > 0 ? `Disconnects in ${compactElapsed(remaining)}` : 'Disconnect pending')
    : null;
  return html`
    <div class="alert-banner alert-banner-amber worker-warning">
      <strong>${warning.message || WORKER_WARNINGS[warning.code] || warning.code}</strong>
      <span class="mono">${warning.code}</span>
      ${deadline ? html`<span>${deadline}</span>` : null}
    </div>
  `;
}

const workerSlotHelp = '1/2 means one of two connected slots is running a partition. At 2/2, both are running partitions. The coordinator gives queued work to eligible idle workers first. If none are idle and this worker’s primary slot is busy, its standby slot can take a matching partition.';

async function drainWorker(workerId) {
  if (!window.confirm(`Drain ${workerId}? It finishes its current batch, then stops. This cannot be undone.`)) return;
  try {
    await apiPost(`/api/v1/workers/${encodeURIComponent(workerId)}/drain`);
  } catch (err) {
    if (err.status !== 404) {
      window.alert(`Could not drain ${workerId} (${err.message}).`);
      return;
    }
  }
  try {
    await refreshAll();
  } catch {
    // The drain was accepted; the next poll refreshes the list.
  }
}

function renderWorkerRow(w, now) {
  const expanded = state.expandedWorkers.has(w.workerId);
  const active = w.activePartitionIds || (w.activePartitionId ? [w.activePartitionId] : []);
  const slots = w.connectedSlots ?? (w.state === 'OFFLINE' ? 0 : 1);
  const detailId = `worker-detail-${encodeURIComponent(w.workerId)}`;
  return html`
    <tbody>
      <tr class="worker-summary">
        <td>
          <button class="worker-disclosure" type="button" ...${originHint(w.workerId + ' · Worker origin · ' + originLabel([w.origin]))}
            data-focus-id=${detailId + '-toggle'} aria-label=${'Details for ' + w.workerId + ' · Worker origin · ' + originLabel([w.origin])}
            aria-expanded=${String(expanded)} aria-controls=${expanded ? detailId : null}
            onClick=${() => {
              if (expanded) state.expandedWorkers.delete(w.workerId);
              else state.expandedWorkers.add(w.workerId);
              renderApp();
            }}>
            <span class="worker-chevron" aria-hidden="true">›</span>${originIcon(originLabel([w.origin]))}<span class="worker-name mono">${w.workerId}</span>
          </button>
        </td>
        <td>${statusBadge(w.state === 'OFFLINE' && w.origin === 'github-actions' && w.reservationTerminated ? 'FINISHED' : w.state)}
          ${isLowDisk(w) ? html`<span class="badge badge-failed">LOW DISK</span>` : null}
          ${warningList(w).length ? html`<span class="badge badge-warning">Warning</span>` : null}
        </td>
        <td class="worker-slots" title=${[workerSlotHelp, ...active].join('\n')}>
          ${slots ? html`<span aria-label=${`${active.length} of ${slots} slots in use`}>${active.length} / ${slots}</span>
            <div class="worker-slot-meter" aria-hidden="true">${Array.from({length: slots}, (_, i) =>
              html`<i class=${i < active.length ? 'occupied' : ''}></i>`)}</div>` : '—'}
        </td>
        <td class="worker-activity">${w.state === 'IDLE' ? `Idle for ${compactElapsed(now - (w.stateUpdatedAt || now))}` : renderWorkerStatus(w, now)}
          <small class="muted">Last heartbeat ${formatAgo(w.lastHeartbeatAt)}</small>
          ${permissions().manage && (w.state === 'IDLE' || w.state === 'BUSY') ? html`<button class="btn btn-sm" type="button" data-action="drain-worker"
            data-focus-id=${`drain-${w.workerId}`} aria-label=${'Drain ' + w.workerId}
            onClick=${() => drainWorker(w.workerId)}>Drain</button>` : null}
        </td>
      </tr>
      ${expanded ? html`<tr id=${detailId} class="worker-detail"><td colspan="4">
        <div class="worker-detail-grid">
          <div>
            <div><strong>Worker ID</strong> <span class="mono">${w.workerId}</span></div><div><strong>Worker origin</strong> ${originIndicator([w.origin], 'Worker origin')}</div>
            <div><strong>Hostname</strong> <span class="mono">${w.host || '—'}</span></div>
            <div><strong>Version</strong> <span class="mono">${w.version || '—'}</span></div>
            <div class="worker-mobile-activity">${renderWorkerStatus(w, now)} · Last heartbeat ${formatAgo(w.lastHeartbeatAt)}
              ${permissions().manage && (w.state === 'IDLE' || w.state === 'BUSY') ? html`<button class="btn btn-sm" type="button" data-action="drain-worker"
                data-focus-id=${`drain-mobile-${w.workerId}`} aria-label=${'Drain ' + w.workerId}
                onClick=${() => drainWorker(w.workerId)}>Drain</button>` : null}
            </div>
            ${active.length ? html`<div><strong>Partitions</strong> <span class="mono">${active.join(', ')}</span></div>` : null}
            <div class="worker-tags">${visibleCapabilities(w.capabilities).map(([k, v]) => html`<span class="tag mono">${k}=${v}</span>`)}</div>
            ${warningList(w).map(warning => renderWorkerWarning(warning, now))}
            ${w.state === 'OFFLINE' ? deleteRecordButton('worker', w.workerId) : null}
          </div>
          ${renderWorkerCacheTelemetry(w)}
        </div>
      </td></tr>` : null}
    </tbody>`;
}

function renderWorkerGroup(label, workers, now, deleted = false) {
  const slotHelpId = `slots-help-${encodeURIComponent(workers[0].poolId || 'unpooled')}`;
  const page = paginate(`workers-${workers[0].poolId || 'unpooled'}`, workers, 25,
    `${state.workerStateFilter}|${state.workerQuery.trim().toLowerCase()}`);
  return html`
    <section class="card worker-group">
      <div class="card-header">
        <h2 class="card-title">${label} ${deleted ? html`<span class="badge badge-offline">Deleted</span>` : null}</h2>
        <span class="muted">${workers.length} ${workers.length === 1 ? 'worker' : 'workers'}</span>
      </div>
      <div class="table-wrap" data-scroll-key="workers">
        <table class="workers-table">
          <thead><tr>
            <th scope="col">Worker</th><th scope="col">State</th><th scope="col">
              <span class="worker-slot-help" tabindex="0" data-focus-id=${slotHelpId} aria-describedby=${slotHelpId}>Slots in use</span>
              <span class="worker-slot-tooltip" id=${slotHelpId} role="tooltip">${workerSlotHelp}</span>
            </th>
            <th scope="col" class="worker-activity">Activity</th>
          </tr></thead>
          ${page.items.map(w => renderWorkerRow(w, now))}
        </table>
      </div>
      ${page.controls}
    </section>
  `;
}

function renderWorkerResults() {
  const q = state.workerQuery.trim().toLowerCase();
  const filtered = state.workers.filter(w => {
    if (state.workerStateFilter === 'CONNECTED') {
      if (w.state === 'OFFLINE') return false;
    } else if (state.workerStateFilter === 'LOW_DISK') {
      if (!isLowDisk(w)) return false;
    } else if (state.workerStateFilter === 'WARNING') {
      if (!warningList(w).length) return false;
    } else if (state.workerStateFilter !== 'ALL' && w.state !== state.workerStateFilter) return false;
    if (!q) return true;
    const capStr = Object.entries(w.capabilities || {}).map(([k, v]) => `${k}=${v}`).join(' ').toLowerCase();
    return (w.workerId || '').toLowerCase().includes(q)
      || (w.host || '').toLowerCase().includes(q)
      || capStr.includes(q);
  });
  filtered.sort((a, b) => Number(a.state === 'OFFLINE') - Number(b.state === 'OFFLINE')
    || a.workerId.localeCompare(b.workerId, undefined, { numeric: true }));
  const now = Date.now();
  return html`<div id="worker-results">
      ${filtered.length === 0 ? html`<div class="card"><div class="empty-state">No workers match the current filter.</div></div>` : null}
      ${groupWorkersByPool(filtered).filter(group => group.workers.length).map(group =>
        renderWorkerGroup(group.name, group.workers, now, group.deleted))}
    </div>`;
}

function renderWorkersPool() {
  const states = ['CONNECTED', 'ALL', 'IDLE', 'BUSY', 'WARNING', 'DRAINING', 'OFFLINE', 'LOW_DISK'];
  const busy = state.workers.filter(w => w.state === 'BUSY').length;
  const idle = state.workers.filter(w => w.state === 'IDLE').length;

  return html`
    <div>
      <div class="page-header">
        <div>
          <h1 class="page-title">Workers</h1>
          <p class="page-subtitle">${state.workers.length} workers, ${busy} busy, ${idle} idle</p>
        </div>
      </div>

      <div class="toolbar">
        <input
          class="search-input workers-search"
          data-focus-id="workers-search"
          aria-label="Filter workers by worker ID, host, or capability"
          type="search"
          placeholder="Filter by worker ID, host, or capability"
          title="Filter by worker ID, host, or capability (e.g. gpu, docker, macos)"
          value=${state.workerQuery}
          onInput=${e => {
            state.workerQuery = e.target.value;
            document.getElementById('worker-results').replaceWith(renderWorkerResults());
          }}
        />
        <div class="pill-group" aria-label="Worker state filters">
          ${states.map(st => html`
            <button
              class=${`filter-pill ${state.workerStateFilter === st ? 'active' : ''}`}
              aria-pressed=${String(state.workerStateFilter === st)} data-focus-id=${`worker-state-${st}`}
              onClick=${() => { state.workerStateFilter = st; renderApp(); }}
            >${st === 'LOW_DISK' ? 'LOW DISK' : st}</button>
          `)}
        </div>
      </div>

      ${renderWorkerResults()}
    </div>
  `;
}

function poolPath(poolId) {
  return `${AGENT_POOLS_API}/${encodeURIComponent(poolId)}`;
}

function newPoolDraft(pool) {
  return {
    touched: new Set(),
    displayName: pool?.displayName || '',
    edited: false,
    splitAheadWorkers: String(pool?.splitAheadWorkers ?? 0),
    maxSlotsPerWorker: pool?.maxSlotsPerWorker ?? null,
    minWorkers: String(pool?.minWorkers ?? ''),
    maxWorkers: String(pool?.maxWorkers ?? ''),
    capabilities: { chips: { ...pool?.capabilities }, saved: pool?.capabilities, input: '' }
  };
}

function isCurrentPoolVisit(visit) {
  return visit === poolViewSeq && state.view === 'pools' && location.hash === buildHash();
}

function hasWorkerLimits(pool) {
  return pool?.provisioningRevision == null && pool?.minWorkers != null && pool?.maxWorkers != null;
}

function showsPoolData() {
  return state.view === 'pools' || state.view === 'workers' || state.view === 'overview';
}

async function loadPools() {
  if (!showsPoolData()) return;
  if (poolRefreshInFlight) {
    poolRefreshPending = true;
    return;
  }
  poolRefreshInFlight = true;
  poolRefreshPending = false;
  const revision = poolDataRevision;
  const visit = poolViewSeq;
  const poolId = state.selectedPoolId;
  const isCurrent = () => revision === poolDataRevision && !state.poolMutationInFlight;
  const isCurrentDetail = () => isCurrent() && isCurrentPoolVisit(visit);
  try {
    const list = apiGet(AGENT_POOLS_API).then(pools => {
      if (!isCurrent()) return;
      state.pools = pools;
      state.poolListError = '';
    }).catch(err => {
      if (isCurrent() && err.message !== 'Unauthorized') {
        state.poolListError = `Could not load worker pools (${err.message}).`;
      }
    });
    const detail = poolId ? apiGet(poolPath(poolId)).then(async result => {
      if (!isCurrentDetail()) return;
      state.poolDetail = result;
      state.poolDetailError = '';
      // Live updates must leave the user's unsaved changes alone.
      if (!state.poolDraft?.edited) state.poolDraft = newPoolDraft(result.pool);
      if (result.pool.provisioningRevision != null && !state.provisioning?.edited) {
        const saved = await apiGet(poolPath(poolId) + '/provisioning');
        const catalogue = permissions().admin ? await apiGet('/api/v1/provisioning/providers') : [];
        if (!isCurrentDetail() || state.provisioning?.edited) return;
        state.providerCatalogue = catalogue;
        state.provisioning = {saved, binding:draftBinding(catalogue.find(p => p.id === saved.configuration?.providerId), saved)};
      }
      if (hasWorkerLimits(result.pool)) {
        refreshDemand(); // independent: a slow demand read must not hold back the page
      } else {
        stopDemandRefresh();
        state.poolDemand = null;
      }
    }).catch(err => {
      if (!isCurrentDetail() || err.message === 'Unauthorized') return;
      stopDemandRefresh();
      // A count from an earlier read must not stand beside the error.
      if (hasWorkerLimits(state.poolDetail?.pool)) state.poolDemand = { unavailable: true };
      if (err.status === 404) {
        state.poolDetail = null;
        state.poolDemand = null;
        state.poolSecret = null;
        state.poolDetailError = 'This worker pool is no longer available.';
      } else {
        state.poolDetailError = `Could not refresh worker pool (${err.message}).`;
      }
    }) : null;
    await Promise.all([list, detail]);
    if (showsPoolData()) renderApp();
  } finally {
    poolRefreshInFlight = false;
    if (poolRefreshPending && showsPoolData()) loadPools();
  }
}

function schedulePoolRefresh() {
  if (poolRefreshTimer) return;
  poolRefreshTimer = setTimeout(() => {
    poolRefreshTimer = null;
    loadPools();
  }, 140);
}

/** Reads the open pool's demand soon: one read at a time, and another one after changes that arrive during it. */
function refreshDemand() {
  if (!hasWorkerLimits(state.poolDetail?.pool)) return;
  if (demandRequest) {
    demandPending = true;
    return;
  }
  if (demandTimer) return;
  demandTimer = setTimeout(readDemand, Math.max(0, lastDemandReadAt + DEMAND_MIN_INTERVAL_MS - Date.now()));
}

async function readDemand() {
  demandTimer = null;
  const visit = poolViewSeq;
  const revision = poolDataRevision;
  const request = new AbortController();
  demandRequest = request;
  lastDemandReadAt = Date.now();
  const timeout = setTimeout(() => request.abort(), DEMAND_TIMEOUT_MS);
  let demand;
  try {
    demand = await apiGet(poolPath(state.selectedPoolId) + '/demand', request.signal);
  } catch (err) {
    demand = err.message === 'Unauthorized' ? null : { unavailable: true };
  } finally {
    clearTimeout(timeout);
  }
  if (demandRequest !== request) return;
  demandRequest = null;
  if (!demand) return;
  // An answer from before a save is out of date; the reload after the save reads again.
  if (revision === poolDataRevision && !state.poolMutationInFlight && isCurrentPoolVisit(visit)) {
    state.poolDemand = demand;
    renderApp();
  }
  if (demandPending) {
    demandPending = false;
    refreshDemand();
  }
}

function stopDemandRefresh() {
  clearTimeout(demandTimer);
  demandTimer = null;
  demandRequest?.abort();
  demandRequest = null;
  demandPending = false;
  lastDemandReadAt = 0;
}

const capabilityHint = 'Enter a key or key=value using letters, numbers, periods, underscores, or hyphens.';

function capabilityEntries(value) {
  if (!value.trim()) return [];
  const entries = [];
  for (const entry of value.split(',')) {
    const [key, value = 'true', extra] = entry.split('=').map(part => part.trim());
    const token = /^[A-Za-z0-9._-]+$/;
    if (extra !== undefined || !token.test(key) || !token.test(value)) return null;
    entries.push([key, value]);
  }
  return entries;
}

function commitCapabilityChips(editor) {
  const entries = capabilityEntries(editor.input);
  if (!entries) return false;
  editor.chips = { ...editor.chips, ...Object.fromEntries(entries) };
  editor.input = '';
  return true;
}

const capabilityRules = { capabilities: value => !capabilityEntries(value) && capabilityHint };

// Internal capabilities saved on a pool are hidden but kept. One that the user enters or changes is shown.
function editableCapabilities({ chips, saved }) {
  return Object.entries(chips).filter(([key, value]) => !isInternalCapability(key) || saved?.[key] !== value);
}

// With `attrs`, the caller renders the label, help and error, and `attrs` identifies and describes the input.
function renderCapabilityEditor({ label, id, editor, touched, disabled, onChange, onInput, onInvalid, attrs }) {
  const add = () => {
    touched?.add('capabilities');
    if (commitCapabilityChips(editor)) onChange?.();
    else onInvalid?.();
    renderApp();
  };
  return html`
    <div class="capability-editor">
      ${attrs ? null : html`<label class="dashboard-label" for=${id}>${label}</label>`}
      <div class="dashboard-actions">
        <input class="search-input" id=${id} name="capabilities" data-focus-id=${id} type="text" autocomplete="off"
          placeholder="e.g. docker, jdk=21" value=${editor.input} disabled=${disabled} ...${attrs}
          onInput=${e => { editor.input = e.target.value; onInput?.(); }}
          onKeyDown=${e => { if (e.key === 'Enter' && !e.isComposing) { e.preventDefault(); add(); } }} />
        <button class="btn btn-sm" type="button" disabled=${disabled} onClick=${add}>Add</button>
      </div>
      <div class="dashboard-actions">
        ${editableCapabilities(editor).map(([key, value]) => html`
          <span class="tag mono">
            ${key}=${value}
            <button type="button" class="chip-remove" disabled=${disabled}
              aria-label=${`Remove ${key}=${value}`}
              onClick=${() => { delete editor.chips[key]; onChange?.(); renderApp(); }}>×</button>
          </span>
        `)}
      </div>
      ${attrs ? null : html`<small class="form-error" id=${`${id}-error`} hidden></small>`}
    </div>
  `;
}

function renderReadOnlyCapabilities(capabilities) {
  const entries = visibleCapabilities(capabilities);
  return html`
    <div class="capability-editor">
      <span class="dashboard-label" id="pool-capabilities-label">Mandatory capabilities</span>
      <div class="dashboard-actions" role="list" aria-labelledby="pool-capabilities-label" aria-describedby="pool-capabilities-help">
        ${entries.map(([key, value]) => html`<span class="tag mono" role="listitem">${key}=${value}</span>`)}
        ${entries.length ? null : html`<span class="muted" role="listitem">None</span>`}
      </div>
      <small class="muted" id="pool-capabilities-help">Edit in the pool's provisioning settings.</small>
    </div>
  `;
}

// The pool's capabilities, edited as part of a provisioning revision.
function provisioningCapabilities(current) {
  return (binding, reset, attrs) => {
    const editor = current.capabilityEditor ||= { input: '' };
    editor.chips = binding.capabilities;
    return renderCapabilityEditor({
      id: attrs.id, editor, disabled: attrs.disabled, attrs, onInput: reset,
      onChange: () => { reset(); binding.capabilities = editor.chips; },
      onInvalid: () => { current.errors = { ...current.errors, capabilities: capabilityHint }; }
    });
  };
}

async function runPoolMutation(action, operation) {
  if (state.poolMutationInFlight) return;
  const visit = poolViewSeq;
  const isCurrent = () => isCurrentPoolVisit(visit) && !state.authError;
  state.poolMutationInFlight = true;
  state.poolMutationError = '';
  renderApp();
  try {
    await operation(isCurrent);
  } catch (err) {
    if (isCurrent()) state.poolMutationError = `Could not ${action} (${err.message}).`;
  } finally {
    state.poolMutationInFlight = false;
    // Reload after the write, including partial saves. Any GET started before it finished is stale.
    poolDataRevision++;
    if (showsPoolData()) {
      renderApp();
      loadPools();
    }
  }
}

function revealPoolSecret(poolId, generated) {
  if (state.selectedPoolId === poolId && generated?.secretKey) {
    state.poolSecret = { poolId, keyId: generated.metadata.keyId, value: generated.secretKey };
  }
}

function bindPoolFields(form, rules, touched) {
  if (!form) return;
  const validation = validateFields(form, rules, touched);
  form.addEventListener('submit', event => {
    if (validation.valid()) return;
    const invalid = form.querySelector('[aria-invalid=true]');
    const section = invalid?.closest('details');
    if (section && !section.open) {
      section.open = true;
      invalid.focus();
    }
    event.preventDefault();
    event.stopImmediatePropagation();
  }, true);
}

function saveAgentPool(e) {
  e.preventDefault();
  const draft = state.poolDraft;
  const poolId = state.selectedPoolId;
  const generate = e.submitter?.value === 'generate';
  const displayName = draft.displayName.trim();
  const provisioned = poolId ? state.poolDetail?.pool?.provisioningRevision != null : draft.mode === 'on-demand';
  if (!commitCapabilityChips(draft.capabilities) && !provisioned) {
    draft.schedulingOpen = true;
    renderApp();
    document.getElementById('pool-capabilities')?.focus();
    return;
  }
  if (!poolId && draft.mode === 'on-demand') {
    beginProvisioning(draft);
    return;
  }
  const headroom = Number(draft.splitAheadWorkers);
  // An on-demand pool's capabilities change only with its provisioning settings.
  const capabilities = provisioned ? state.poolDetail.pool.capabilities : draft.capabilities.chips;
  const request = { displayName, capabilities, splitAheadWorkers: headroom };
  if (state.poolDetail?.pool?.provisioningRevision == null) {
    request.maxSlotsPerWorker = draft.maxSlotsPerWorker;
    // Sent even when empty: an update keeps the stored value of a limit that is left out.
    request.minWorkers = draft.minWorkers === '' ? null : Number(draft.minWorkers);
    request.maxWorkers = draft.maxWorkers === '' ? null : Number(draft.maxWorkers);
  }
  runPoolMutation('save worker pool', async isCurrent => {
    if (!poolId) {
      await apiPost(AGENT_POOLS_API, request);
      if (isCurrent()) {
        state.poolDraft = null;
        state.provisioning = null;
      }
      return;
    }
    const updated = await apiPut(poolPath(poolId), request);
    if (isCurrent()) {
      state.poolDraft = newPoolDraft(updated);
      state.poolDemand = null; // counted for the limits before this save
    }
    if (generate) {
      try {
        const key = await apiPost(`${poolPath(poolId)}/keys`);
        if (isCurrent()) revealPoolSecret(poolId, key);
      } catch (err) {
        if (isCurrent()) state.poolMutationError = `Pool saved. Could not generate registration key (${err.message}).`;
      }
    }
  });
}

function deleteAgentPool(pool) {
  if (!window.confirm(`Delete "${pool.displayName}"? Connected workers will receive a warning and be disconnected after the grace period.`)) return;
  runPoolMutation('delete worker pool', async isCurrent => {
    await apiDelete(poolPath(pool.poolId));
    if (isCurrent() && state.selectedPoolId) setView('pools');
  });
}

function moveAgentPool(poolId, destination) {
  const ids = state.pools.map(pool => pool.poolId);
  const from = ids.indexOf(poolId);
  if (from < 0 || from === destination || destination < 0 || destination >= ids.length) return;
  ids.splice(from, 1);
  ids.splice(destination, 0, poolId);
  runPoolMutation('save pool priority', async isCurrent => {
    const pools = await apiPut('/api/v1/agent-pools/priority', { poolIds: ids });
    if (!isCurrent()) return;
    state.pools = pools;
  });
}

function startPoolDrag(e, poolId) {
  if (state.poolMutationInFlight) {
    e.preventDefault();
    return;
  }
  state.draggedPoolId = poolId;
  e.dataTransfer.setData('text/plain', poolId);
  e.dataTransfer.effectAllowed = 'move';
}

function dropOnPool(e, targetId) {
  if (!state.draggedPoolId) return;
  e.preventDefault();
  const sourceId = state.draggedPoolId;
  state.draggedPoolId = null;
  const index = state.pools.findIndex(pool => pool.poolId === targetId);
  moveAgentPool(sourceId, index);
  renderApp();
}

async function copyDashboardText(value, element) {
  try {
    await navigator.clipboard.writeText(value);
    showToast('Copied to clipboard');
  } catch {
    // The Clipboard API may be unavailable when the coordinator is served over plain HTTP.
    if (element instanceof HTMLInputElement) {
      element.focus();
      element.select();
    } else {
      const range = document.createRange();
      range.selectNodeContents(element);
      window.getSelection()?.removeAllRanges();
      window.getSelection()?.addRange(range);
    }
  }
}

function renderAgentPoolTable() {
  const pools = state.pools;
  const busy = state.poolMutationInFlight;
  if (!pools) {
    return state.poolListError ? null : html`<div class="card"><div class="empty-state" role="status">Loading worker pools…</div></div>`;
  }
  if (pools.length === 0) {
    return html`<div class="card"><div class="empty-state">No worker pools configured.</div></div>`;
  }
  return html`
    <div class="card table-wrap" data-scroll-key="pools">
      <table class="agent-pool-table" aria-label="Worker pools in priority order">
        <thead><tr>
          <th scope="col">Priority</th><th scope="col">Display name</th><th scope="col">ID</th>
          <th scope="col">Workers</th><th scope="col">Headroom</th><th scope="col">Capabilities</th><th scope="col">Registration keys</th>
          <th scope="col">Actions</th>
        </tr></thead>
        <tbody>${pools.map((pool, i) => {
          const caps = visibleCapabilities(pool.capabilities);
          return html`
            <tr onDragOver=${e => {
              if (state.draggedPoolId) { e.preventDefault(); e.dataTransfer.dropEffect = 'move'; }
            }} onDragEnter=${e => {
              if (state.draggedPoolId !== null) e.currentTarget.classList.add('pool-drop-target');
            }} onDragLeave=${e => {
              if (!e.currentTarget.contains(e.relatedTarget)) e.currentTarget.classList.remove('pool-drop-target');
            }} onDrop=${e => dropOnPool(e, pool.poolId)}>
              <td>
                <div class="dashboard-actions">
                  ${permissions().manage ? html`<span class="pool-drag-handle" draggable="true" aria-hidden="true" title="Drag to reorder"
                    onDragStart=${e => startPoolDrag(e, pool.poolId)}
                    onDragEnd=${() => { state.draggedPoolId = null; renderApp(); }}>⠿</span>
                  <span class="mono">${i + 1}</span>
                  <button class="btn btn-sm" aria-label=${`Move ${pool.displayName} up`}
                    aria-disabled=${String(busy || i === 0)} data-focus-id=${`pool-up-${pool.poolId}`}
                    onClick=${() => moveAgentPool(pool.poolId, i - 1)}>Up</button>
                  <button class="btn btn-sm" aria-label=${`Move ${pool.displayName} down`}
                    aria-disabled=${String(busy || i === pools.length - 1)} data-focus-id=${`pool-down-${pool.poolId}`}
                    onClick=${() => moveAgentPool(pool.poolId, i + 1)}>Down</button>
                ` : html`<span class="mono">${i + 1}</span>`}
                </div>
              </td>
              <td><strong>${pool.displayName}</strong><div class="muted">${pool.provisioningRevision == null ? 'Independently managed' :
                html`<span class="provider-identity">${originIcon(originLabel([pool.providerId]))} ${pool.providerId ? originLabel([pool.providerId]) + ' · ' : ''}On demand</span>`}</div></td>
              <td>
                <div class="dashboard-actions pool-id">
                  <code class="mono">${pool.poolId}</code>
                  <button class="btn btn-sm" aria-label=${`Copy ID for ${pool.displayName}`}
                    onClick=${e => copyDashboardText(pool.poolId, e.currentTarget.previousElementSibling)}>Copy ID</button>
                </div>
                ${pool.provisioningRevision != null ? html`<details><summary>Maven settings</summary>
                  <code class="mono">${'-Dcitrus.test.distribution.poolId=' + pool.poolId}</code>
                  <button class="btn btn-sm" onClick=${e => copyDashboardText(e.currentTarget.previousElementSibling.textContent,
                    e.currentTarget.previousElementSibling)}>Copy Maven setting</button></details>` : null}
              </td>
              <td>${pool.connectedWorkers} connected<br/><small class="muted">${pool.busyWorkers} busy · ${pool.idleWorkers} idle</small></td>
              <td>${pool.splitAheadWorkers ?? 0}</td>
              <td>${caps.slice(0, 3).map(([key, value]) => html`<span class="tag mono">${key}=${value}</span>`)}
                ${caps.length > 3 ? html`<span class="muted">+ ${caps.length - 3} more</span>` : null}
                ${caps.length === 0 ? '—' : null}
              </td>
              <td>${pool.activeKeyCount} active</td>
              <td><div class="dashboard-actions">
                ${permissions().manage ? html`<button class="btn btn-sm" onClick=${() => setView('pools', null, pool.poolId)}>Manage</button>` : null}
                ${permissions().admin ? html`<button class="btn btn-sm btn-danger" disabled=${busy} onClick=${() => deleteAgentPool(pool)}>Delete</button>` : null}
              </div></td>
            </tr>
          `;
        })}</tbody>
      </table>
    </div>
  `;
}

async function beginProvisioning(draft) {
  try {
    const catalogue = await apiGet('/api/v1/provisioning/providers');
    if (state.poolDraft !== draft) return;
    if (!catalogue.length) throw new Error('No worker providers are installed.');
    state.providerCatalogue = catalogue;
    if (state.provisioning) state.provisioning.binding.capabilities = { ...draft.capabilities.chips };
    else state.provisioning = {binding:draftBinding(catalogue[0], {}, draft.capabilities.chips)};
    draft.configure = true;
  } catch (error) { state.poolMutationError = error.message; }
  renderApp();
}

function provisioningCard() {
  const current = state.provisioning;
  const poolId = state.selectedPoolId;
  if (!current) {
    if (!poolId || !state.poolDetail || state.poolDetail.pool.provisioningRevision != null) return null;
    return html`<section class="card"><div class="card-header"><h2 class="card-title">Worker provisioning</h2></div>
      <div class="card-body">Independently managed</div></section>`;
  }
  if (poolId && !current.configuring) {
    const saved = current.saved.configuration || current.saved;
    const name = state.providerCatalogue.find(provider => provider.id === saved.providerId)?.displayName || originLabel([saved.providerId]);
    return html`<section class="card"><div class="card-header"><h2>Worker provisioning</h2></div>
      <div class="card-body"><strong class="provider-identity">${originIcon(originLabel([saved.providerId]))} ${name} · On demand</strong>
      <p>Maximum ${saved.maxConcurrentWorkers} workers · Slots per worker ${saved.settings?.maxSlotsPerWorker ?? saved.maxSlotsPerWorker ?? 1} · Registration timeout ${saved.registrationTimeoutMs / 60000} min</p>
      ${permissions().admin ? html`<button class="btn" onClick=${() => {
        current.configuring = true; current.edited = true; renderApp();
      }}>Configure provisioning</button>` : html`<p>An administrator can update provisioning settings.</p>`}</div></section>`;
  }
  async function submit(save) {
    if (current.busy) return;
    current.busy = true;
    current.edited = true;
    renderApp();
    try {
      const binding = current.binding;
      if (current.capabilityEditor) {
        if (!commitCapabilityChips(current.capabilityEditor)) {
          current.errors = {capabilities: capabilityHint};
          current.feedback = 'Check the highlighted settings.';
          return;
        }
        binding.capabilities = current.capabilityEditor.chips;
      }
      const path = poolId ? poolPath(poolId) + '/provisioning/validate' : '/api/v1/provisioning/validate';
      const report = await apiPost(path + '?details=true', binding);
      if (state.provisioning !== current) return;
      const errors = report.errors;
      current.checks = report.checks;
      current.errors = Object.fromEntries(errors.map(e => [e.fieldKey, e.message]));
      current.feedback = errors.length ? 'Check the highlighted settings.' :
        (binding.providerId === 'github-actions' ? 'Workflow readable · Actions write granted · dispatch untested.' : 'Configuration verified.');
      if (errors.length || !save) return;
      if (poolId) {
        await apiPut(poolPath(poolId) + '/provisioning', binding);
        if (state.provisioning !== current) return;
        current.edited = false;
        current.configuring = false;
        await loadPools();
      } else {
        const draft = state.poolDraft;
        const visit = poolViewSeq;
        await apiPost(AGENT_POOLS_API, {displayName:draft.displayName.trim(), capabilities:binding.capabilities,
          splitAheadWorkers:Number(draft.splitAheadWorkers), provisioning:binding});
        if (!isCurrentPoolVisit(visit) || state.poolDraft !== draft || state.provisioning !== current) return;
        state.poolDraft = null;
        state.provisioning = null;
        await loadPools();
      }
    } catch (e) {
      const key = fieldError(e.reason);
      if (key) current.errors = {[key]: e.reason};
      current.feedback = key ? 'Check the highlighted settings.' : e.reason || e.message;
    }
    finally { current.busy = false; if (state.view === 'pools') renderApp(); }
  }
  return provisioningEditor(current, state.providerCatalogue, renderApp, () => submit(false), () => submit(true),
    poolId ? null : () => {
      state.poolDraft.capabilities.chips = { ...current.binding.capabilities };
      state.poolDraft.configure = false;
      renderApp();
    },
    () => {
      if (poolId) {
        const provider = state.providerCatalogue.find(p => p.id === current.saved.configuration.providerId);
        state.provisioning = {saved: current.saved, binding: draftBinding(provider, current.saved)};
        renderApp();
      } else {
        cancelPoolCreation();
      }
    }, provisioningCapabilities(current));
}

function cancelPoolCreation() {
  state.poolDraft = null;
  state.provisioning = null;
  state.poolMutationError = '';
  renderApp();
}

function renderWorkerLimits(draft, busy) {
  const input = (name, label, min) => html`<label class="dashboard-label">${label}
    <input class="search-input" data-focus-id=${'pool-' + name} type="number" name=${name}
      min=${min} max="1000" step="1" value=${draft[name]} disabled=${busy} aria-describedby="pool-limits-help"
      onInput=${e => { draft[name] = e.target.value; draft.edited = true; }} />
  </label>`;
  return html`<fieldset class="pool-limits">
    <legend>Autoscaling limits</legend>
    <div class="pool-grid">
      ${input('minWorkers', 'Minimum workers', 0)}
      ${input('maxWorkers', 'Maximum workers', 1)}
    </div>
    <small class="muted" id="pool-limits-help">Leave both empty if no autoscaler reads this pool. Set split-ahead headroom and execution slots too, so new workers find work.</small>
  </fieldset>`;
}

/** Field rule for one worker limit; the two limits are filled in together or not at all. */
function workerLimitRule(lowest, otherName) {
  const range = `Enter a whole number from ${lowest} to 1000.`;
  return (value, form, field) => {
    if (field.validity.badInput) return range;
    const other = form.elements.namedItem(otherName).value;
    if (!value) return other !== '' && 'Enter both limits or leave both empty.';
    const count = Number(value);
    if (!Number.isInteger(count) || count < lowest || count > 1000) return range;
    return otherName === 'maxWorkers' && other !== '' && count > Number(other)
      && 'The minimum cannot be above the maximum.';
  };
}

function renderPoolDemand(pool) {
  const demand = state.poolDemand;
  if (!hasWorkerLimits(pool) || !demand) return null;
  const text = demand.unavailable ? 'Demand is unavailable right now.' :
    `Demand now: ${demand.wantedWorkers} ${demand.wantedWorkers === 1 ? 'worker' : 'workers'} wanted ` +
    `(${demand.waitingPartitions} waiting, ${demand.runningPartitions} running) · ` +
    `Limits ${demand.minWorkers} to ${demand.maxWorkers}`;
  return html`<p class="page-subtitle">${text}</p>`;
}

function renderAgentPoolForm() {
  const busy = state.poolMutationInFlight;
  const draft = state.poolDraft;
  const pool = state.poolDetail?.pool;
  if (!pool && draft.configure) return provisioningCard();
  const independent = pool ? pool.provisioningRevision == null : draft.mode !== 'on-demand';
  const scheduling = html`<div class="pool-grid">
        ${independent ? renderCapabilityEditor({
          label: 'Mandatory capabilities', id: 'pool-capabilities', editor: draft.capabilities, touched: draft.touched, disabled: busy,
          onInput: () => { draft.edited = true; }, onChange: () => { draft.edited = true; }
        }) : pool ? renderReadOnlyCapabilities(pool.capabilities) : null}
        <label class="dashboard-label">Split-ahead headroom
          <input class="search-input" data-focus-id="pool-split-ahead" type="number" name="splitAheadWorkers"
            min="0" max="100" step="1" value=${draft.splitAheadWorkers} disabled=${busy}
            aria-describedby="pool-split-ahead-help"
            onInput=${e => { draft.splitAheadWorkers = e.target.value; draft.edited = true; }} />
          <small class="muted" id="pool-split-ahead-help">Extra batches per submission for workers you plan to add. Set before the build starts. 0 = split as today.</small>
        </label>
        ${independent ? html`<label class="dashboard-label" for="pool-slots">Execution slots per worker
          <select id="pool-slots" class="search-input" data-focus-id="pool-slots" name="maxSlotsPerWorker" disabled=${busy}
            onChange=${e => {
              draft.maxSlotsPerWorker = e.target.value ? Number(e.target.value) : null;
              draft.edited = true;
            }}>
            <option value="" selected=${draft.maxSlotsPerWorker == null}>Use worker setting</option>
            ${[1, 2].map(n => html`<option value=${n} selected=${draft.maxSlotsPerWorker === n}>${n}</option>`)}
          </select>
        </label>` : null}
        ${independent ? renderWorkerLimits(draft, busy) : null}
      </div>`;
  return html`
    <section class=${pool ? 'card' : 'card pool-wizard'}>
      ${pool ? html`<div class="card-header"><h2 class="card-title">Edit Pool</h2>
        <code class="mono pool-id">${pool.poolId}</code></div>` : null}
      <form id="pool-editor" class="card-body dashboard-form" onSubmit=${saveAgentPool}>
        ${!pool && permissions().admin ? html`<fieldset class="pool-source">
          <legend>How will workers join?</legend><div class="pool-grid">
          ${[['independent','Independently managed','Register workers that you start yourself.'],
             ['on-demand','On demand','CTD starts workers when a build needs them.']].map(([mode,title,help]) => html`
            <label class="pool-choice"><input type="radio" name="mode" data-focus-id=${mode} value=${mode}
              checked=${(draft.mode || 'independent') === mode}
              onChange=${() => { draft.mode = mode; renderApp(); }}/>
              <span><strong>${title}</strong><small>${help}</small></span></label>`)}
          </div></fieldset>` : null}
        <label class="dashboard-label pool-name">${pool ? 'Display name' : 'Pool name'}
          <input class="search-input" name="displayName" data-focus-id="pool-name" type="text" required
            placeholder="e.g. Payments CI workers" value=${draft.displayName} disabled=${busy}
            onInput=${e => { draft.displayName = e.target.value; draft.edited = true; }} />
        </label>
        ${pool ? scheduling : html`<details class="pool-scheduling" open=${draft.schedulingOpen}
          onToggle=${e => { if (e.currentTarget.isConnected) draft.schedulingOpen = e.currentTarget.open; }}>
          <summary>Scheduling options</summary>${scheduling}</details>`}
        <div class=${pool ? 'dashboard-actions' : 'dashboard-actions pool-footer'}>
          ${!pool ? html`<button class="btn" type="button" disabled=${busy} onClick=${cancelPoolCreation}>Cancel</button>` : null}
          <button class="btn btn-primary" type="submit" disabled=${busy}>${pool ? 'Save' : draft.mode === 'on-demand' ? 'Continue to provider →' : 'Create pool'}</button>
          ${pool && permissions().admin ? html`
            <button class="btn" type="submit" value="generate" disabled=${busy}>Save and generate registration key</button>
            <button class="btn btn-danger" type="button" disabled=${busy} onClick=${() => deleteAgentPool(pool)}>Delete</button>` : null}
          ${pool && !permissions().admin ? html`<button class="btn" type="button" disabled=${busy}
            onClick=${() => { state.poolDraft = newPoolDraft(pool); renderApp(); }}>Cancel</button>` : null}
        </div>
      </form>
    </section>
  `;
}

function generatePoolKey(e, poolId) {
  e.preventDefault();
  const description = state.poolKeyDescription.trim();
  runPoolMutation('generate registration key', async isCurrent => {
    const generated = await apiPost(`${poolPath(poolId)}/keys`, { description });
    if (isCurrent()) {
      state.poolKeyDescription = '';
      state.poolKeyTouched.clear();
      revealPoolSecret(poolId, generated);
    }
  });
}

function revokePoolKey(poolId, keyId) {
  runPoolMutation('revoke registration key', async isCurrent => {
    await apiPost(`${poolPath(poolId)}/keys/${encodeURIComponent(keyId)}/revoke`);
    if (isCurrent() && state.poolSecret?.keyId === keyId) state.poolSecret = null;
  });
}

function renderPoolSecret(poolId) {
  const secret = state.poolSecret;
  if (secret?.poolId !== poolId) return null;
  return html`
    <div class="alert-banner alert-banner-amber" role="status">
      <strong>Registration key generated</strong>
      <p>Copy this registration key now. It is shown once.</p>
      <div class="dashboard-actions">
        <input class="search-input secret-key mono" type="text" readonly autocomplete="off" spellcheck="false"
          aria-label="One-time registration key" data-focus-id="pool-secret" value=${secret.value} />
        <button class="btn" onClick=${e => copyDashboardText(secret.value, e.currentTarget.previousElementSibling)}>Copy key</button>
        <button class="btn" onClick=${() => { state.poolSecret = null; renderApp(); }}>Dismiss</button>
      </div>
    </div>
  `;
}

function formatDateTime(epochMs) {
  return epochMs ? new Date(epochMs).toLocaleString() : '—';
}

function renderRegistrationKeys() {
  const { pool, registrationKeys } = state.poolDetail;
  const { poolId } = pool;
  const busy = state.poolMutationInFlight;
  const keyPage = paginate('pool-keys', registrationKeys, 25, poolId);
  return html`
    <section class="card">
      <div class="card-header"><h2 class="card-title">Registration Keys</h2></div>
      <form id="pool-key-editor" class="card-body dashboard-actions" onSubmit=${e => generatePoolKey(e, poolId)}>
        <label class="dashboard-label">Key description (optional)
          <input class="search-input" type="text" name="description" value=${state.poolKeyDescription} data-focus-id="pool-key-description"
            disabled=${busy} onInput=${e => { state.poolKeyDescription = e.target.value; }} />
        </label>
        <button class="btn" type="submit" disabled=${busy}>Generate key</button>
      </form>
      ${registrationKeys.length ? html`
        <div class="table-wrap" data-scroll-key="pool-keys">
          <table>
            <thead><tr>
              <th scope="col">Key ID</th><th scope="col">Prefix</th><th scope="col">Description</th><th scope="col">Created</th>
              <th scope="col">Last used</th><th scope="col">Last used by</th><th scope="col">Status</th><th scope="col">Actions</th>
            </tr></thead>
            <tbody>${keyPage.items.map(key => html`
              <tr>
                <td class="mono">${key.keyId}</td>
                <td class="mono">${key.keyPrefix}</td>
                <td>${key.description || '—'}</td>
                <td>${formatDateTime(key.createdAt)}</td>
                <td>${formatDateTime(key.lastUsedAt)}</td>
                <td class="mono">${key.lastUsedBy || '—'}</td>
                <td>${key.revokedAt ? html`<span class="badge badge-offline">Revoked</span> ${formatDateTime(key.revokedAt)}`
                  : html`<span class="badge badge-idle">Active</span>`}</td>
                <td>${key.revokedAt ? '—' : html`
                  <button class="btn btn-sm btn-danger" disabled=${busy}
                    onClick=${() => revokePoolKey(poolId, key.keyId)}>Revoke</button>`}</td>
              </tr>
            `)}</tbody>
          </table>
        </div>
        ${keyPage.controls}
      ` : html`<div class="empty-state">No registration keys.</div>`}
    </section>
  `;
}

function renderAgentPools() {
  const poolId = state.selectedPoolId;
  const pool = state.poolDetail?.pool;
  const error = state.poolMutationError || (poolId ? state.poolDetailError : state.poolListError);
  if (!poolId && state.poolDraft) {
    const draft = state.poolDraft;
    return html`<div><button class="btn pool-back" disabled=${state.poolMutationInFlight || state.provisioning?.busy} onClick=${cancelPoolCreation}>‹ Worker Pools</button>
      <div class="page-header"><div><h1 class="page-title">${draft.configure ? 'Configure provisioning' : 'Create pool'}</h1>
      <p class="page-subtitle">${draft.configure ? draft.displayName + ' · On demand' : 'Choose a worker source and name the pool.'}</p></div></div>
      ${error ? html`<p class="alert-banner alert-banner-rose" role="alert">${error}</p>` : null}
      ${renderAgentPoolForm()}</div>`;
  }
  return html`
    <div>
      <div class="page-header">
        <div>
          <h1 class="page-title">${pool ? pool.displayName : 'Worker Pools'}</h1>
          ${pool
            ? html`<p class="page-subtitle">${pool.connectedWorkers} connected · ${pool.busyWorkers} busy · ${pool.idleWorkers} idle</p>`
            : html`<p class="page-subtitle">Manage worker groups, scheduling priority, and registration keys.</p>`}
          ${renderPoolDemand(pool)}
        </div>
        ${permissions().admin ? html`<a class="btn" href="#provisioners">Issue provisioner credential</a>` : null}
        ${poolId ? html`<button class="btn" onClick=${() => setView('pools')}>All Worker Pools</button>` : permissions().manage ? html`
          <button class="btn btn-primary" disabled=${state.poolDraft !== null || state.poolMutationInFlight}
            onClick=${() => { state.poolDraft = newPoolDraft(); state.provisioning = null; state.poolMutationError = ''; renderApp(); }}>Create Pool</button>` : null}
      </div>
      ${error ? html`<div class="alert-banner alert-banner-rose" role="alert">${error}</div>` : null}
      ${poolId ? renderPoolSecret(poolId) : null}
      ${permissions().manage && state.poolDraft && (!poolId || pool) ? renderAgentPoolForm() : null}
      ${pool ? (permissions().admin ? renderRegistrationKeys() : null) : (!poolId ? renderAgentPoolTable() : (!state.poolDetailError
        ? html`<div class="card"><div class="empty-state" role="status">Loading worker pool…</div></div>` : null))}
      ${pool ? provisioningCard() : null}
    </div>
  `;
}

function stopUsageRefresh() {
  clearTimeout(usageRefreshTimer);
  usageRefreshTimer = null;
  usageRequest?.abort();
  usageRequest = null;
}

async function loadUsage(reset = false) {
  if (reset) {
    stopUsageRefresh();
    state.usage = null;
    state.usageError = '';
    state.usageSelections.clear();
  }
  if (state.view !== 'usage' || usageRequest) return;
  const request = new AbortController();
  usageRequest = request;
  const params = new URLSearchParams({ window: state.usageWindow });
  const filters = Object.entries(state.usageFilter.chips).map(([key, value]) => `${key}=${value}`);
  if (filters.length) params.set('filter', filters.join(','));
  try {
    const response = await apiGetResponse(`/api/v1/usage?${params}`, request.signal);
    const usage = await response.json();
    if (usageRequest !== request) return;
    const intervalHeader = response.headers.get(USAGE_INTERVAL_HEADER);
    const configuredInterval = intervalHeader && /^\d+$/.test(intervalHeader) ? Number(intervalHeader) : 0;
    usageRefreshIntervalMs = Number.isFinite(configuredInterval) && configuredInterval > 0
      ? Math.min(configuredInterval, MAX_TIMEOUT_MS) : DEFAULT_USAGE_REFRESH_INTERVAL_MS;
    state.usage = usage;
    state.usageError = '';
  } catch (err) {
    if (usageRequest !== request) return;
    if (err.message !== 'Unauthorized') state.usageError = `Could not load historical usage (${err.message}).`;
  } finally {
    if (usageRequest === request) {
      usageRequest = null;
      usageRefreshTimer = setTimeout(() => loadUsage(), usageRefreshIntervalMs);
      renderApp();
    }
  }
}

const USAGE_WINDOWS = [['1h', '1 hour'], ['24h', '24 hours'], ['7d', '7 days']];
const ACTIVE_JOBS_METRICS = [{ key: 'activeJobs', label: 'Active jobs', color: 'var(--blue-text)' }];
const UTILIZATION_METRICS = [
  { key: 'utilized', label: 'Utilized', color: 'var(--emerald-text)' },
  { key: 'desired', label: 'Desired', color: 'var(--amber-text)', dash: '8 5' },
  { key: 'connected', label: 'Connected', color: 'var(--blue-text)', dash: '2 4' }
];

function renderHistoricalUsage() {
  const usage = state.usage;
  // A blur or pointer event from a replaced chart can only update its old selection map.
  const selections = state.usageSelections = new Map(state.usageSelections);
  return html`
    <div>
      <div class="page-header"><h1 class="page-title">Historical Usage</h1></div>
      <section class="card card-body usage-controls">
        <form id="usage-filter-form" onSubmit=${e => e.preventDefault()}>
          ${renderCapabilityEditor({
            label: 'Filter by capability or requirement', id: 'usage-filter', editor: state.usageFilter,
            touched: state.usageFilter.touched, onChange: () => loadUsage(true)
          })}
        </form>
        <div class="pill-group" aria-label="Usage time window">
          ${USAGE_WINDOWS.map(([value, label]) => html`
            <button class=${`filter-pill ${state.usageWindow === value ? 'active' : ''}`}
              aria-pressed=${String(state.usageWindow === value)} data-focus-id=${`usage-${value}`}
              onClick=${() => {
                if (value === state.usageWindow) return;
                state.usageWindow = value;
                loadUsage(true);
                renderApp();
              }}>${label}</button>
          `)}
        </div>
      </section>
      ${state.usageError ? html`<div class="alert-banner alert-banner-rose" role="alert">${state.usageError}</div>` : null}
      ${usage ? html`
        <p id="usage-instructions" class="usage-instructions muted">Hover over a chart or use the arrow keys to inspect a time bucket.</p>
        ${renderUsageChart('usage-jobs', 'Active jobs', usage.series, ACTIVE_JOBS_METRICS, state.usageWindow, selections)}
        ${renderUsageChart('usage-workers', 'Worker utilization', usage.series, UTILIZATION_METRICS, state.usageWindow, selections)}
        <h2 class="usage-section-heading">Worker pool utilization</h2>
        ${usage.pools.length ? usage.pools.map(pool => renderUsageChart(
          `usage-pool-${pool.poolId}`, pool.displayName, pool.points, UTILIZATION_METRICS, state.usageWindow, selections))
          : html`<div class="card"><div class="empty-state">No worker pools match this filter.</div></div>`}
      ` : (!state.usageError ? html`<div class="card"><div class="empty-state" role="status">Loading historical usage…</div></div>` : null)}
    </div>
  `;
}

function historyProjectLabel(test) {
  const scope = test.projectScope || '';
  return scope.startsWith('key:') && !scope.startsWith('key:workspace:')
    ? scope.slice(4)
    : (test.projectName || 'Unknown project');
}

async function openHistoryRuns(test) {
  const selection = { test, runs: null, error: false };
  state.historyRunDetails = selection;
  renderApp();
  document.querySelector('[data-focus-id="close-test-runs"]')?.focus();
  const query = new URLSearchParams({
    projectScope: test.projectScope || 'name:',
    workUnitKey: test.workUnitKey || '',
    className: test.className || '',
    testName: test.testName || '',
    limit: '30'
  });
  try {
    selection.runs = await apiGet(`/api/v1/tests/history/runs?${query}`);
  } catch {
    selection.error = true;
  }
  if (state.historyRunDetails === selection) renderApp();
}

function renderTestHistory() {
  const q = state.historyQuery.trim().toLowerCase();
  const projects = new Map(state.history.map(h => [h.projectScope || 'name:', historyProjectLabel(h)]));
  const matching = state.history.filter(h =>
    (!state.historyProject || (h.projectScope || 'name:') === state.historyProject)
    && (!q || [h.className, h.testName, h.workUnitKey, historyProjectLabel(h)]
      .some(value => (value || '').toLowerCase().includes(q))));
  const failed = matching.filter(h => h.lastStatus === 'FAILED');
  const flaky = matching.filter(h => h.flakyRuns > 0);
  const filtered = state.historyOutcome === 'flaky' ? flaky
    : state.historyOutcome === 'failed' ? failed : [...matching];
  filtered.sort((a, b) => {
    if (state.historySort === 'duration') return b.avgDurationMs - a.avgDurationMs;
    if (state.historySort === 'attempts') return b.totalRuns - a.totalRuns;
    return Number(b.lastStatus === 'FAILED') - Number(a.lastStatus === 'FAILED')
      || (b.flakyRuns || 0) - (a.flakyRuns || 0) || b.avgDurationMs - a.avgDurationMs;
  });
  const historyPage = paginate('history', filtered, 25,
    `${state.historyProject}|${state.historyOutcome}|${state.historySort}|${q}`);
  const filters = [
    ['all', 'All tests', matching.length],
    ['failed', 'Last attempt failed', failed.length],
    ['flaky', 'Flaky', flaky.length]
  ];

  return html`
    <div>
      <div class="page-header">
        <div>
          <h1 class="page-title">Test History</h1>
          <p class="page-subtitle">Find failing, flaky, or slow tests and open the sessions that recorded them.</p>
        </div>
      </div>

      <div class="history-controls">
        <div class="toolbar">
          <input class="search-input" data-focus-id="history-search" type="search" aria-label="Search tests"
            placeholder="Search by test class or method…" value=${state.historyQuery}
            onInput=${e => { state.historyQuery = e.target.value; renderApp(); }} />
          <button class="btn picker-trigger" type="button" aria-haspopup="dialog" data-focus-id="history-project"
              aria-label=${'Filter by project: ' + (projects.get(state.historyProject) || 'All projects')}
              onClick=${() => openPicker({
                trigger: 'history-project', title: 'Filter by project', prompt: 'Search projects',
                selected: state.historyProject,
                options: [{ key: '', label: 'All projects', pinned: true },
                  ...[...projects].sort((a, b) => a[1].localeCompare(b[1])).map(([key, label]) => ({ key, label }))],
                onSelect: key => { state.historyProject = key; renderApp(); }
              })}><span>${projects.get(state.historyProject) || 'All projects'}</span></button>
          <span class="dashboard-select">
            <select aria-label="Sort tests" data-focus-id="history-sort" value=${state.historySort}
                onChange=${e => { state.historySort = e.target.value; renderApp(); }}>
              <option value="attention">Failures and flaky first</option>
              <option value="duration">Slowest first</option>
              <option value="attempts">Most attempts first</option>
            </select>
          </span>
        </div>
        <div class="pill-group" aria-label="Filter by outcome">
          ${filters.map(([id, label, count]) => html`
            <button class=${`filter-pill${state.historyOutcome === id ? ' active' : ''}`}
                aria-pressed=${String(state.historyOutcome === id)}
                data-focus-id=${`history-filter-${id}`}
                onClick=${() => { state.historyOutcome = id; syncHash(); renderApp(); }}>
              ${label} <span class="history-filter-count">${state.historyLoaded ? count : '—'}</span>
            </button>
          `)}
        </div>
        ${state.historyOutcome === 'flaky' ? html`
          <p class="history-filter-note">Tests that passed after a worker retry. Select View runs to see the attempts by session.</p>
        ` : null}
      </div>

      ${state.historyError ? html`
        <div class="alert-banner alert-banner-amber" role="status">
          <span>${state.historyLoaded ? 'Could not refresh test history. Showing the last loaded results.' : 'Could not load test history.'}</span>
          <button type="button" class="btn btn-sm" aria-label="Retry loading test history"
              data-focus-id="history-retry" onClick=${() => loadHistory(true)}>Retry</button>
        </div>` : null}
      <div class="card" hidden=${state.historyError && !state.historyLoaded}>
        ${!state.historyLoaded
          ? (state.historyError ? null : html`<div class="empty-state" role="status">Loading test history…</div>`)
          : filtered.length === 0
          ? html`<div class="empty-state" role="status">No test records match these filters.</div>`
          : html`
            <div class="table-wrap" data-scroll-key="history">
              <table>
                <thead><tr>
                  <th>Test case</th><th>Attempts</th><th>Attempt pass rate</th><th>Avg duration</th>
                  <th>Last outcome</th><th>Sessions</th>
                </tr></thead>
                <tbody>
                  ${historyPage.items.map((h, index) => {
                    const passed = h.passedRuns ?? Math.max(0, (h.totalRuns || 0) - (h.failedRuns || 0));
                    const rate = h.totalRuns > 0 ? Math.round(passed / h.totalRuns * 100) : 0;
                    return html`
                      <tr>
                        <td>
                          <div class="history-test-name">${h.testName || h.workUnitKey}</div>
                          <div class="mono history-test-context">${h.className}</div>
                          <div class="history-test-context">${historyProjectLabel(h)}</div>
                        </td>
                        <td class="mono">${h.totalRuns}</td>
                        <td>
                          <div class="history-rate">
                            <div class="progress-mini"><span class="progress-seg-pass" style=${`width:${rate}%`}></span></div>
                            <span class="mono">${rate}%</span>
                          </div>
                        </td>
                        <td class="mono">${formatDuration(h.avgDurationMs)}</td>
                        <td>
                          ${statusBadge(h.lastStatus)}
                          ${h.flakyRuns > 0 ? html`<div class="history-recovery">${h.flakyRuns} ${h.flakyRuns === 1 ? "recovery" : "recoveries"}</div>` : null}
                        </td>
                        <td><button type="button" class="btn btn-sm history-open"
                            data-focus-id=${`history-runs-${index}`} onClick=${() => openHistoryRuns(h)}>View runs →</button></td>
                      </tr>
                    `;
                  })}
                </tbody>
              </table>
            </div>
            ${historyPage.controls}
          `}
      </div>
    </div>
  `;
}

function renderHistoryRuns(details) {
  const { test, runs, error } = details;
  const grouped = new Map();
  for (const [index, attempt] of (runs || []).entries()) {
    const key = attempt.sessionId || `ungrouped-${index}`;
    if (!grouped.has(key)) grouped.set(key, []);
    grouped.get(key).push(attempt);
  }
  const close = () => { state.historyRunDetails = null; renderApp(); };
  return html`
    <div class="modal-backdrop" onClick=${close}>
      <div class="modal-panel history-runs-panel" role="dialog" aria-modal="true"
          aria-labelledby="history-runs-title" onClick=${e => e.stopPropagation()}>
        <div class="modal-header">
          <div>
            <strong id="history-runs-title">${test.testName || test.workUnitKey}</strong>
            <div class="history-test-context">${historyProjectLabel(test)} · ${test.className}</div>
          </div>
          <button class="btn btn-sm" data-focus-id="close-test-runs" onClick=${close}>Close</button>
        </div>
        <div class="modal-body" data-scroll-key="history-runs">
          ${error ? html`<div class="empty-state">Could not load test runs. <button class="btn btn-sm" onClick=${() => openHistoryRuns(test)}>Retry</button></div>`
            : runs === null ? html`<div class="empty-state" role="status">Loading test runs…</div>`
            : grouped.size === 0 ? html`<div class="empty-state">No recorded attempts for this test.</div>` : html`
              <div class="history-runs-heading">Latest ${runs.length} ${runs.length === 1 ? 'attempt' : 'attempts'} · ${grouped.size} ${grouped.size === 1 ? 'session' : 'sessions'}</div>
              <ul class="history-run-groups">
                ${[...grouped.values()].map(attempts => {
                  const recent = attempts[0];
                  return html`
                    <li class="history-run-group">
                      <div class="history-run-session">
                        <div>
                          <div class="history-run-session-title">${gitLabel(recent.gitBranch)}
                            <code>${gitLabel(recent.gitCommit).slice(0, 8)}</code>
                          </div>
                          <div class="history-test-context">${recent.recordedAt > 0 ? new Date(recent.recordedAt).toLocaleString() : ''}
                            ${recent.sessionId ? html`<span class="mono"> · ${recent.sessionId}</span>` : null}
                          </div>
                        </div>
                        ${recent.sessionId ? html`
                          <a class="btn btn-sm" href=${`#session/${encodeURIComponent(recent.sessionId)}/tests`}
                              onClick=${() => {
                                state.historyRunDetails = null;
                                state.testQuery = test.testName || test.className || '';
                                state.testStatusFilter = 'ALL';
                              }}>Open session →</a>` : null}
                      </div>
                      <ul class="history-attempts">
                        ${attempts.map(run => html`
                          <li>
                            <span>${statusBadge(run.status)}
                              ${run.flaky ? html`<span class="badge badge-flaky">${run.status === 'PASSED' ? 'Recovered' : 'Flaky'}</span>` : null}
                            </span>
                            <span class="history-test-context">${run.rerun ? `Rerun ${run.rerun} · ` : ''}Attempt ${run.attempt || 1}
                              ${run.workerId ? ` · ${run.workerId}` : ''}${run.moduleName ? ` · ${run.moduleName}` : ''}</span>
                            <span class="mono">${formatDuration(run.durationMs)}</span>
                          </li>
                        `)}
                      </ul>
                    </li>
                  `;
                })}
              </ul>`}
        </div>
      </div>
    </div>
  `;
}

let peakRequest = 0;
let partitionPeakLabel = '';
async function openPartition(p) {
  const request = ++peakRequest;
  const session = state.selectedSessionId;
  state.selectedPartition = p;
  partitionPeakLabel = 'Loading…';
  renderApp();
  let label;
  try {
    const { peak } = await apiGet(`/api/v1/sessions/${encodeURIComponent(session)}/partitions/${encodeURIComponent(p.partitionId)}/peak?attempt=${p.attempt}`);
    label = peak > 0 ? `${peak} of ${p.workUnits?.length || 0} work units` : 'No starts recorded';
  } catch {
    label = 'Unavailable';
  }
  if (request === peakRequest && state.selectedSessionId === session && state.selectedPartition?.partitionId === p.partitionId
      && state.selectedPartition.attempt === p.attempt) {
    partitionPeakLabel = label;
    renderApp();
  }
}

/* Per-test logs: saved output of failed tests, shown on the Logs tab of the test window. */

function logIcon() {
  return html`<svg width="14" height="14" viewBox="0 0 24 24" fill="none" stroke="currentColor"
        stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round" aria-hidden="true">
        <path d="M6 3h9l4 4v14H6zM14 3v5h5M9 12h7M9 16h7"/>
      </svg>`;
}

function hasCapturedLog(sessionId, executionId) {
  const summaries = state.testLogSummaries;
  return summaries?.sessionId === sessionId && summaries.captured.has(String(executionId));
}

// Which failed tests have saved output. An older coordinator without the endpoint shows no log icons.
async function loadTestLogSummaries(sessionId, tests) {
  const seq = ++testLogSummarySeq;
  if (!tests.some(t => t.status === 'FAILED')) {
    state.testLogSummaries = { sessionId, captured: new Set() };
    return;
  }
  try {
    const rows = await apiGet(`/api/v1/sessions/${encodeURIComponent(sessionId)}/test-logs`);
    if (seq !== testLogSummarySeq || state.selectedSessionId !== sessionId) return;
    const captured = new Set((Array.isArray(rows) ? rows : [])
      .filter(row => row?.state === 'CAPTURED' && row.executionId)
      .map(row => String(row.executionId)));
    const previous = state.testLogSummaries;
    state.testLogSummaries = { sessionId, captured };
    const changed = previous?.sessionId !== sessionId || previous.captured.size !== captured.size
      || [...captured].some(id => !previous.captured.has(id));
    if (changed && state.view === 'session-detail') renderApp();
  } catch (err) {
    if (seq !== testLogSummarySeq || err.message === 'Unauthorized') return;
    if (state.testLogSummaries?.sessionId !== sessionId) state.testLogSummaries = { sessionId, captured: new Set() };
  }
}

function resetTestExecution() {
  state.selectedTestExecution = null;
  state.testExecutionTab = 'failure';
  state.logFilter = 'ALL';
  state.logQuery = '';
  state.logMatchIndex = 0;
  testLogCache.clear();
  pendingLogScroll = null;
}

function openTestExecution(t, tab = 'failure', render = true) {
  if (state.selectedTestExecution?.id !== t.id) resetTestExecution();
  state.selectedTestExecution = t;
  state.linkedTestExecution = null;
  selectTestExecutionTab(t.status === 'FAILED' ? tab : 'failure', false);
  if (render) {
    syncHash();
    renderApp();
  }
}

function closeTestExecution() {
  resetTestExecution();
  state.linkedTestExecution = null;
  syncHash();
  renderApp();
}

function selectTestExecutionTab(tab, render = true) {
  state.testExecutionTab = tab;
  const t = state.selectedTestExecution;
  if (tab === 'logs' && t) {
    pendingLogScroll = 'bottom';
    ensureTestLog(t);
  }
  if (render) {
    syncHash();
    renderApp();
  }
}

// A shared link names a test of a session that may still be loading.
function resolveLinkedTestExecution() {
  const link = state.linkedTestExecution;
  const detail = state.sessionDetail;
  if (!link || detail?.session?.sessionId !== link.sessionId || !Array.isArray(detail.tests)) return;
  state.linkedTestExecution = null;
  const t = detail.tests.find(test => test.id === link.executionId);
  if (t) {
    openTestExecution(t, link.tab, false);
    syncHash(); // a /logs link to a test that did not fail opens on its details
  } else {
    syncHash();
    showToast('This build session has no test execution with that id.');
  }
}

// A live session may store a failed test's log after the window first asked for it.
function refreshMissingTestLog() {
  const t = state.selectedTestExecution;
  if (t && state.testExecutionTab === 'logs' && testLogCache.get(t.id)?.status === 'missing') ensureTestLog(t);
}

// Fetched when the Logs tab opens and kept until the window closes, so switching tabs is instant.
// A failed or not-found result is fetched again when the tab reopens or the session detail refreshes.
async function ensureTestLog(t) {
  const cached = testLogCache.get(t.id);
  if (cached && cached.status !== 'error' && cached.status !== 'missing') return;
  if (cached?.refreshing) return;
  const entry = { status: 'loading' };
  // "No output was saved" stays on screen while it is checked again.
  const recheck = cached?.status === 'missing';
  if (recheck) cached.refreshing = true;
  else testLogCache.set(t.id, entry);
  const path = `/api/v1/sessions/${encodeURIComponent(state.selectedSessionId)}/test-logs/${encodeURIComponent(t.id)}`;
  try {
    const data = await apiGet(path);
    Object.assign(entry, { status: 'loaded', data }, parseTestLog(data));
  } catch (err) {
    entry.status = err.status === 404 ? 'missing' : 'error';
  }
  if (testLogCache.get(t.id) !== (recheck ? cached : entry)) return;
  testLogCache.set(t.id, entry);
  if (recheck && entry.status === 'missing') return;
  if (state.selectedTestExecution?.id === t.id && state.testExecutionTab === 'logs') pendingLogScroll = 'bottom';
  renderApp();
}

const ANSI_SEQUENCE = /\u001b\[[0-?]*[ -/]*[@-~]|\u001b\][^\u0007\u001b]*(?:\u0007|\u001b\\)?|\u001b[ -/]*[0-~]?|\u009b[0-?]*[ -/]*[@-~]/g;
const CONTROL_CHARACTERS = /[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f]/g;

function stripAnsi(text) {
  return text.replace(ANSI_SEQUENCE, '').replace(/\r\n?/g, '\n').replace(CONTROL_CHARACTERS, '');
}

function logLineLevel(text) {
  if (/ERROR|Exception|Caused by/.test(text)) return 'error';
  if (/WARN/.test(text)) return 'warn';
  return '';
}

// Chunks are in print order. A line continues across chunks of the same stream; GAP marks the part not kept.
function parseTestLog(data) {
  const encoder = new TextEncoder();
  const lines = [];
  let open = null;
  let gapSeen = false;
  let keptBefore = 0;
  let keptAfter = 0;
  for (const chunk of Array.isArray(data?.chunks) ? data.chunks : []) {
    if (chunk?.stream === 'GAP') {
      open = null;
      gapSeen = true;
      lines.push({ gap: true, droppedBytes: Number(chunk.droppedBytes) || 0 });
      continue;
    }
    const raw = typeof chunk?.text === 'string' ? chunk.text : '';
    if (gapSeen) keptAfter += encoder.encode(raw).length;
    else keptBefore += encoder.encode(raw).length;
    const stream = chunk?.stream === 'ERR' ? 'ERR' : 'OUT';
    const parts = stripAnsi(raw).split('\n');
    for (let i = 0; i < parts.length; i++) {
      const last = i === parts.length - 1;
      if (i === 0 && open?.stream === stream) open.text += parts[0];
      else if (parts[i] || !last) lines.push(open = { stream, text: parts[i] });
      if (!last) open = null;
    }
  }
  let number = 0;
  for (const line of lines) {
    if (line.gap) continue;
    line.number = ++number;
    line.level = logLineLevel(line.text);
  }
  return { lines, gapSeen, keptBefore, keptAfter };
}

function formatLogBytes(bytes) {
  const value = Number(bytes) || 0;
  const trim = n => n.toFixed(n < 10 ? 1 : 0).replace(/\.0$/, '');
  if (value < 1024) return `${value} B`;
  if (value < 1024 * 1024) return `${trim(value / 1024)} KiB`;
  return `${trim(value / (1024 * 1024))} MiB`;
}

function logGapLabel(line) {
  return `··· ${formatLogBytes(line.droppedBytes)} not kept ···`;
}

function logPlainText(entry) {
  return entry.lines.map(line => (line.gap ? logGapLabel(line) : line.text)).join('\n') + '\n';
}

function logFileName(t) {
  const base = `${shortClass(t.className) || 'test'}-${t.testName || 'output'}`
    .replace(/[^A-Za-z0-9._-]+/g, '_')
    .replace(/_+/g, '_')
    .replace(/^[._-]+|[._-]+$/g, '')
    .slice(0, 150);
  return `${base || 'test-output'}.log`;
}

function downloadTestLog(t, entry) {
  const url = URL.createObjectURL(new Blob([logPlainText(entry)], { type: 'text/plain;charset=utf-8' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = logFileName(t);
  document.body.appendChild(link);
  link.click();
  link.remove();
  setTimeout(() => URL.revokeObjectURL(url), 0);
}

function stepLogMatch(direction) {
  if (logMatchCount === 0) return;
  state.logMatchIndex = (state.logMatchIndex + direction + logMatchCount) % logMatchCount;
  pendingLogScroll = 'match';
  renderApp();
}

function setLogFilter(filter) {
  state.logFilter = filter;
  state.logMatchIndex = 0;
  pendingLogScroll = 'bottom';
  pendingFocusId = `test-log-filter-${filter}`;
  renderApp();
}

function escapeRegExp(text) {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}

function logStateLine(message) {
  return html`<div class="log-state" role="status">${message}</div>`;
}

function renderLogLine(line, matches, current) {
  if (line.gap) return html`<div class="log-gap">${logGapLabel(line)}</div>`;
  let text = line.text;
  if (matches) {
    text = [];
    let from = 0;
    for (const [start, end, index] of matches) {
      if (start > from) text.push(line.text.slice(from, start));
      text.push(html`<mark class=${`log-match${index === current ? ' current' : ''}`}>${line.text.slice(start, end)}</mark>`);
      from = end;
    }
    if (from < line.text.length) text.push(line.text.slice(from));
  }
  const classes = `log-line log-${line.stream.toLowerCase()}${line.level ? ` log-${line.level}` : ''}`;
  const cue = logLineCue(line);
  return html`<div class=${classes} title=${line.stream === 'ERR' ? 'Standard error' : undefined}><span class="log-ln" aria-hidden="true">${line.number}</span><span class="log-mark" aria-hidden="true">${cue.glyph}</span>${cue.label ? html`<span class="sr-only">${cue.label}: </span>` : null}<span class="log-text">${text}</span></div>`;
}

// Colour is never the only signal: a gutter glyph for sighted users, a hidden label for screen readers.
function logLineCue(line) {
  const labels = [];
  if (line.stream === 'ERR') labels.push('standard error');
  if (line.level === 'error') labels.push('error');
  if (line.level === 'warn') labels.push('warning');
  const glyph = line.level === 'error' ? '\u2715' : line.level === 'warn' ? '\u25B2' : line.stream === 'ERR' ? '\u00BB' : '';
  return { glyph, label: labels.join(', ') };
}

function renderTestLogPanel(t) {
  const entry = testLogCache.get(t.id);
  if (!entry || entry.status === 'loading') {
    return html`<div class="log-skeleton" role="status" aria-label="Loading the log">
      ${[68, 82, 45, 90, 57, 74, 38].map(width => html`<span style=${`width:${width}%`}></span>`)}
    </div>`;
  }
  if (entry.status === 'error') {
    return html`<div class="log-state" role="alert">
      Could not load the log.
      <button class="btn btn-sm" type="button" data-focus-id="test-log-retry"
          onClick=${() => { pendingLogScroll = 'bottom'; ensureTestLog(t); renderApp(); }}>Try again</button>
    </div>`;
  }
  if (entry.status === 'missing') return logStateLine('No output was saved for this test.');

  const log = entry.data || {};
  switch (log.state) {
    case 'EMPTY':
      return logStateLine('This test printed no output.');
    case 'BUDGET_EXCEEDED':
      return logStateLine('Output was not saved for this test because many tests in its batch failed. '
        + (log.reportFile ? `Its output is in the Surefire report ${log.reportFile}.` : 'Its output is in the Surefire report.'));
    case 'NOT_CAPTURED_IN_WORKER':
      return logStateLine('Output capture is not available for tests run inside the worker (forkMode=AUTO). Batches that run in their own process are captured.');
    case 'DISABLED':
      return logStateLine('Output capture is turned off for this build.');
    default:
      if (entry.lines.length === 0) {
        return logStateLine(log.state === 'CAPTURED' ? 'This test printed no output.' : 'No output was saved for this test.');
      }
  }

  const visible = entry.lines.filter(line => line.gap || state.logFilter === 'ALL' || line.stream === state.logFilter);
  const matchesByLine = new Map();
  let total = 0;
  if (state.logQuery) {
    const pattern = new RegExp(escapeRegExp(state.logQuery), 'gi');
    for (const line of visible) {
      if (line.gap) continue;
      const found = [];
      for (const match of line.text.matchAll(pattern)) {
        found.push([match.index, match.index + match[0].length, total++]);
      }
      if (found.length) matchesByLine.set(line, found);
    }
  }
  logMatchCount = total;
  const current = total ? Math.min(state.logMatchIndex, total - 1) : 0;
  state.logMatchIndex = current;
  const label = `Output of ${shortClass(t.className)}#${t.testName}`;
  const lineCount = entry.lines.filter(line => !line.gap).length;
  const digits = String(lineCount).length;

  return html`
    <div class="test-log">
      ${log.truncated ? html`
        <div class="alert-banner alert-banner-amber log-trimmed" role="note">
          <span>
            Trimmed: showing ${entry.gapSeen
              ? `the first ${formatLogBytes(entry.keptBefore)} and the last ${formatLogBytes(entry.keptAfter)}`
              : `the first ${formatLogBytes(entry.keptBefore)}`} of ${formatLogBytes(log.totalBytes)}.
            ${log.reportFile ? html` More of it (up to 1 MiB) is in <code class="mono">${log.reportFile}</code>.` : null}
          </span>
          ${log.reportFile ? html`<button class="btn btn-sm" type="button" data-focus-id="test-log-copy-name"
              onClick=${e => copyDashboardText(log.reportFile, e.currentTarget.parentElement.querySelector('code'))}>Copy name</button>` : null}
        </div>
      ` : null}

      <div class="log-toolbar">
        <div class="pill-group" role="group" aria-label="Show output streams">
          ${[['ALL', 'All'], ['OUT', 'Output'], ['ERR', 'Errors']].map(([key, text]) => html`
            <button type="button" class=${`filter-pill ${state.logFilter === key ? 'active' : ''}`}
                data-focus-id=${`test-log-filter-${key}`} aria-pressed=${String(state.logFilter === key)}
                onClick=${() => setLogFilter(key)}>${text}</button>
          `)}
        </div>
        <div class="log-search">
          <input class="search-input" type="search" data-focus-id="test-log-search"
              aria-label="Search the log" placeholder="Search the log" value=${state.logQuery}
              onInput=${e => {
                state.logQuery = e.target.value;
                state.logMatchIndex = 0;
                pendingLogScroll = 'match';
                renderApp();
              }}
              onKeyDown=${e => {
                if (e.key === 'Enter') {
                  e.preventDefault();
                  stepLogMatch(e.shiftKey ? -1 : 1);
                }
              }} />
          <span class="log-match-count" role="status">${state.logQuery ? (total ? `${current + 1} of ${total}` : 'No matches') : ''}</span>
          <button class="btn btn-sm" type="button" data-focus-id="test-log-prev" disabled=${total === 0}
              aria-label="Previous match" title="Previous match (Shift+Enter)" onClick=${() => stepLogMatch(-1)}>↑</button>
          <button class="btn btn-sm" type="button" data-focus-id="test-log-next" disabled=${total === 0}
              aria-label="Next match" title="Next match (Enter)" onClick=${() => stepLogMatch(1)}>↓</button>
        </div>
        <div class="log-actions">
          <label class="log-wrap-toggle">
            <input type="checkbox" data-focus-id="test-log-wrap" checked=${state.logWrap}
                onChange=${e => {
                  state.logWrap = e.target.checked;
                  localStorage.setItem(STORAGE_LOG_WRAP_KEY, String(state.logWrap));
                  renderApp();
                }} />
            Wrap
          </label>
          <button class="btn btn-sm" type="button" data-focus-id="test-log-copy"
              onClick=${() => copyDashboardText(logPlainText(entry), document.getElementById('test-log-body'))}>Copy</button>
          <button class="btn btn-sm" type="button" data-focus-id="test-log-download"
              onClick=${() => downloadTestLog(t, entry)}>Download</button>
        </div>
      </div>

      <div id="test-log-body" class=${`log-body${state.logWrap ? ' wrap' : ''}`} tabindex="0" role="region"
          aria-label=${label} data-scroll-key=${`test-log-${t.id}`} style=${`--log-ln-width:${digits + 2}ch`}>
        ${visible.length === 0
          ? html`<div class="log-gap">No ${state.logFilter === 'ERR' ? 'error' : 'standard'} output in the saved log.</div>`
          : visible.map(line => renderLogLine(line, matchesByLine.get(line), current))}
      </div>
      <div class="log-footer">
        <span>${lineCount.toLocaleString()} line${lineCount === 1 ? '' : 's'} · ${formatLogBytes(log.keptBytes ?? (entry.keptBefore + entry.keptAfter))} kept</span>
        <button class="btn btn-sm" type="button" data-focus-id="test-log-top" onClick=${() => {
          const body = document.getElementById('test-log-body');
          body?.scrollTo({ top: 0 });
          body?.focus({ preventScroll: true });
        }}>Jump to top</button>
      </div>
    </div>
  `;
}

const TEST_EXECUTION_TABS = [['failure', 'Failure'], ['logs', 'Logs']];

function onTestTabKeyDown(e) {
  const keys = TEST_EXECUTION_TABS.map(([key]) => key);
  const index = keys.indexOf(state.testExecutionTab);
  const next = {
    ArrowRight: keys[(index + 1) % keys.length],
    ArrowLeft: keys[(index - 1 + keys.length) % keys.length],
    Home: keys[0],
    End: keys[keys.length - 1]
  }[e.key];
  if (!next) return;
  e.preventDefault();
  pendingFocusId = `test-tab-${next}`;
  if (next !== state.testExecutionTab) selectTestExecutionTab(next);
  else renderApp();
}

function renderTestExecutionTabs() {
  return html`
    <div class="subtabs modal-tabs" role="tablist" aria-label="Test execution details">
      ${TEST_EXECUTION_TABS.map(([key, text]) => {
        const selected = state.testExecutionTab === key;
        return html`<button type="button" role="tab" id=${`test-tab-${key}`} data-focus-id=${`test-tab-${key}`}
            class=${`subtab-btn ${selected ? 'active' : ''}`} aria-selected=${String(selected)}
            aria-controls=${selected ? `test-panel-${key}` : undefined} tabindex=${selected ? '0' : '-1'}
            onKeyDown=${onTestTabKeyDown}
            onClick=${() => { pendingFocusId = `test-tab-${key}`; if (!selected) selectTestExecutionTab(key); }}>${text}</button>`;
      })}
    </div>
  `;
}

function renderModals() {
  if (state.historyRunDetails && state.view === 'history') return renderHistoryRuns(state.historyRunDetails);
  if (state.selectedPartition) {
    const p = state.selectedPartition;
    const workUnits = p.workUnits || [];
    const partTests = (state.sessionDetail?.tests || []).filter(
      t => t.partitionId === p.partitionId && t.attempt === p.attempt
    );
    const inputPaths = p.inputPaths || [];
    const outputPaths = p.outputPaths || [];
    const producedOutputs = p.producedOutputs || [];
    const visibleRequirements = visibleCapabilities(p.requiredCapabilities);
    const hasWorkspaceDetails = Boolean(
      p.moduleName
      || p.forkWorkspace
      || (p.workingDirectory && p.workingDirectory !== '.')
      || inputPaths.length > 0
      || outputPaths.length > 0
      || producedOutputs.length > 0
    );

    return html`
      <div class="modal-backdrop" onClick=${() => { state.selectedPartition = null; renderApp(); }}>
        <div class="modal-panel" onClick=${e => e.stopPropagation()}>
          <div class="modal-header">
            <div>
              <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                <strong class="mono" style="font-size:16px">${p.partitionId}</strong>
                ${statusBadge(p.state)}
                <span class="tag mono">attempt #${p.attempt}</span>
                <span class="tag">${workUnits.length} scheduled work ${workUnits.length === 1 ? 'unit' : 'units'}</span>
              </div>
              <div style="font-size:12px;color:var(--text-muted);margin-top:3px">
                Assigned worker: <strong class="mono">${p.workerId || 'unassigned'}</strong> ${p.workerId ? originIndicator([p.workerOrigin], 'Assignment origin') : null} · Est. ${formatDuration(p.estimatedDurationMs)}
              </div>
              <div title="Peak number of distinct work units with tests in progress, from the start and finish events received for this attempt when the dialog opened.">
                Observed peak: <strong>${partitionPeakLabel}</strong>
              </div>
            </div>
            <button class="btn btn-sm" onClick=${() => { state.selectedPartition = null; renderApp(); }}>✕ Close</button>
          </div>
          <div class="modal-body" data-scroll-key=${`partition-${p.partitionId}-${p.attempt}`}>
            ${renderPartitionTiming(p, partTests)}
            ${p.errorMessage ? html`
              <div class=${`alert-banner ${p.state === 'FAILED' ? 'alert-banner-rose' : 'alert-banner-amber'}`}>
                ${p.errorMessage}
              </div>
            ` : null}

            <h3 style="margin:0 0 8px;font-size:13px;text-transform:uppercase;color:var(--text-muted)">Required Capabilities</h3>
            <div style="margin-bottom:16px">
              ${visibleRequirements.length === 0
                ? html`<span style="color:var(--text-muted)">No additional placement constraints</span>`
                : visibleRequirements.map(([k, v]) => html`<span class="tag mono">${k}=${v}</span>`)}
            </div>

            ${hasWorkspaceDetails ? html`
              <div style="margin-bottom:16px">
                <h3 style="margin:0 0 8px;font-size:13px;text-transform:uppercase;color:var(--text-muted)">Workspace & External Test Resources</h3>
                <div class="kv-grid">
                  <div class="kv-box">
                    <div class="kv-label">Module</div>
                    <div class="kv-val mono">${p.moduleName || '—'}</div>
                  </div>
                  <div class="kv-box">
                    <div class="kv-label">Isolation Mode</div>
                    <div class="kv-val">${p.timing?.reusedJvm === true ? 'Worker JVM' : p.timing?.reusedJvm === false ? 'Isolated JVM' : 'Unavailable'}</div>
                  </div>
                  <div class="kv-box">
                    <div class="kv-label">Working Directory</div>
                    <div class="kv-val mono">${p.workingDirectory || '.'}</div>
                  </div>
                </div>
                ${inputPaths.length > 0 ? html`
                  <div style="margin-bottom:8px">
                    <div style="font-size:11.5px;font-weight:700;color:var(--text-muted);margin-bottom:4px">Materialized Inputs (${inputPaths.length})</div>
                    <div>${inputPaths.map(ip => html`<span class="tag mono">${ip}</span>`)}</div>
                  </div>
                ` : null}
                ${outputPaths.length > 0 ? html`
                  <div style="margin-bottom:8px">
                    <div style="font-size:11.5px;font-weight:700;color:var(--text-muted);margin-bottom:4px">Declared Outputs (${outputPaths.length})</div>
                    <div>${outputPaths.map(op => html`<span class="tag mono">${op}</span>`)}</div>
                  </div>
                ` : null}
                ${producedOutputs.length > 0 ? html`
                  <div>
                    <div style="font-size:11.5px;font-weight:700;color:var(--emerald-text);margin-bottom:4px">Collected Outputs (${producedOutputs.length})</div>
                    <div>${producedOutputs.map(op => html`<span class="tag tag-resource mono">${op}</span>`)}</div>
                  </div>
                ` : null}
              </div>
            ` : null}

            <h3 style="margin:0 0 8px;font-size:13px;text-transform:uppercase;color:var(--text-muted)">Scheduled Work Units (${workUnits.length})</h3>
            <div style="display:flex;flex-direction:column;gap:6px;margin-bottom:16px">
              ${workUnits.map(u => html`
                <div style="padding:8px 12px;border-radius:8px;background:var(--bg-subtle);display:flex;justify-content:space-between;gap:8px">
                  <span class="mono" style="font-size:12.5px">${u.key}</span>
                  <span class="mono" style="font-size:12px;color:var(--text-muted)">est. ${formatDuration(u.estimatedDurationMs)}</span>
                </div>
              `)}
            </div>

            ${partTests.length > 0 ? html`
              <div>
                <h3 style="margin:0 0 8px;font-size:13px;text-transform:uppercase;color:var(--text-muted)">Recorded Test Outcomes (${partTests.length})</h3>
                <div style="display:flex;flex-direction:column;gap:6px">
                  ${partTests.map(t => html`
                    <div style="padding:8px 12px;border-radius:8px;border:1px solid var(--border-color);display:flex;justify-content:space-between;align-items:center">
                      <div>
                        <div style="font-weight:600">${t.testName}</div>
                        <div class="mono" style="font-size:11px;color:var(--text-muted)">${shortClass(t.className)}</div>
                      </div>
                      <div style="display:flex;align-items:center;gap:8px">
                        ${t.flaky ? html`<span class="badge badge-flaky">FLAKY</span>` : null}
                        ${statusBadge(t.status)}
                        <span class="mono" style="font-size:12px">${formatDuration(t.durationMs)}</span>
                      </div>
                    </div>
                  `)}
                </div>
              </div>
            ` : null}
          </div>
        </div>
      </div>
    `;
  }

  if (state.selectedTestExecution) {
    const t = state.selectedTestExecution;
    // A failed test gets Failure and Logs tabs; any other test shows its details without tabs.
    const failed = t.status === 'FAILED';
    const tab = failed ? state.testExecutionTab : 'failure';
    return html`
      <div class="modal-backdrop" onClick=${closeTestExecution}>
        <div class=${`modal-panel${failed ? ' test-detail-panel' : ''}`} onClick=${e => e.stopPropagation()}>
          <div class="modal-header">
            <div>
              <div style="display:flex;align-items:center;gap:8px;flex-wrap:wrap">
                ${statusBadge(t.status)}
                ${t.flaky ? html`<span class="badge badge-flaky">FLAKY ${runLabel(t)}</span>` : null}
                <strong style="font-size:15px">${t.testName}</strong>
              </div>
              <div class="mono" style="font-size:12px;color:var(--text-muted);margin-top:3px">${t.className}</div>
            </div>
            <button class="btn btn-sm" onClick=${closeTestExecution}>✕ Close</button>
          </div>
          ${failed ? renderTestExecutionTabs() : null}
          <div class=${`modal-body${tab === 'logs' ? ' test-log-panel' : ''}`} data-scroll-key=${`execution-${t.id}${tab === 'logs' ? '-logs' : ''}`}
              role=${failed ? 'tabpanel' : undefined} id=${failed ? `test-panel-${tab}` : undefined}
              aria-labelledby=${failed ? `test-tab-${tab}` : undefined}>
            ${tab === 'logs' ? renderTestLogPanel(t) : html`
            <div style="margin-bottom:12px;font-size:13px">
              ${t.partitionId === 'local' ? 'Executed on Maven host' : html`Worker: <strong class="mono">${t.workerId}</strong> · Partition: <strong class="mono">${t.partitionId}</strong>`} (${runLabel(t)}) · Duration: <strong class="mono">${formatDuration(t.durationMs)}</strong>
            </div>
            ${t.endpoints?.length ? html`<div style="margin-bottom:14px">
              Endpoints: ${t.endpoints.map(ep => html`<span class="tag tag-endpoint mono">${ep}</span>`)}
            </div>` : null}
            ${t.errorMessage ? html`<div style="margin-bottom:10px;font-weight:600;color:var(--rose-text)">${t.errorMessage}</div>` : null}
            ${t.stackTrace ? html`<pre class="stacktrace-box" data-scroll-key=${`trace-detail-${t.id}`}>${t.stackTrace}</pre>` : html`<div style="color:var(--text-muted)">No failure stack trace recorded for this test execution.</div>`}
            `}
          </div>
        </div>
      </div>
    `;
  }

  return null;
}

function renderMainView() {
  switch (state.view) {
    case 'sessions': return renderSessionsExplorer();
    case 'session-detail': return renderSessionDetail();
    case 'workers': return renderWorkersPool();
    case 'pools': return renderAgentPools();
    case 'usage': return renderHistoricalUsage();
    case 'history': return renderTestHistory();
    default: return renderOverview();
  }
}

let renderedRoute;
let renderAfterPicker;

function applyPendingLogView(root) {
  const logBody = pendingLogScroll && root.querySelector('#test-log-body');
  if (logBody) {
    if (pendingLogScroll === 'bottom') {
      logBody.scrollTop = logBody.scrollHeight;
    } else {
      const mark = logBody.querySelector('.log-match.current');
      if (mark) {
        // Scroll only the log box, never the window behind the test window.
        const box = logBody.getBoundingClientRect();
        const rect = mark.getBoundingClientRect();
        const gutter = logBody.querySelector('.log-ln')?.offsetWidth || 0;
        logBody.scrollTop += rect.top - box.top - (logBody.clientHeight - rect.height) / 2;
        if (rect.left < box.left + gutter || rect.right > box.left + logBody.clientWidth) {
          logBody.scrollLeft += rect.left - box.left - gutter - 24;
        }
      }
    }
    pendingLogScroll = null;
  }
  if (pendingFocusId) {
    root.querySelector(`[data-focus-id="${CSS.escape(pendingFocusId)}"]`)?.focus({ preventScroll: true });
    pendingFocusId = null;
  }
}

/**
 * A number input never tells where its cursor is, so the focused element itself moves into the new page,
 * taking the attributes, value and listeners of the element rendered in its place.
 */
function keepNumberInput(input, rendered) {
  if (input?.type !== 'number' || rendered?.type !== 'number') return;
  // Moved before it changes: leaving the old form fires focusout, whose validator must see the old value.
  rendered.replaceWith(input);
  for (const name of input.getAttributeNames()) {
    if (!rendered.hasAttribute(name)) input.removeAttribute(name);
  }
  for (const name of rendered.getAttributeNames()) input.setAttribute(name, rendered.getAttribute(name));
  input.disabled = rendered.disabled;
  // Writing an unchanged number would move the cursor or erase a half-typed one.
  if (!Object.is(input.valueAsNumber, rendered.valueAsNumber)) input.value = rendered.value;
  for (const [type, listener] of input.templateListeners || []) input.removeEventListener(type, listener);
  input.templateListeners = rendered.templateListeners;
  for (const [type, listener] of input.templateListeners || []) input.addEventListener(type, listener);
}

export function renderApp() {
  const root = document.getElementById('app');
  if (!dashboardActive || !root || state.draggedPoolId) return;

  // A test window or a change of history filter keeps focus and scroll on the underlying page.
  const route = state.view === 'history' ? '#history' : detailRouteOf(buildHash());
  const samePage = route === renderedRoute;
  // Replacing the select dismisses its platform picker, even if focus is restored.
  clearTimeout(renderAfterPicker);
  if (samePage && !state.authError && window.CSS?.supports('selector(select:open)') && root.querySelector('select:open')) {
    renderAfterPicker = setTimeout(renderApp, 250);
    return;
  }
  const pageX = window.scrollX;
  const pageY = window.scrollY;
  const offsets = new Map();
  if (samePage) {
    for (const panel of root.querySelectorAll('[data-scroll-key]')) {
      if (panel.scrollLeft || panel.scrollTop) {
        offsets.set(panel.dataset.scrollKey, [panel.scrollLeft, panel.scrollTop]);
      }
    }
  }

  // Preserve focused input and cursor position across DOM replacement
  const active = document.activeElement;
  const focusId = active && active.getAttribute ? active.getAttribute('data-focus-id') : null;
  const selStart = active && typeof active.selectionStart === 'number' ? active.selectionStart : null;
  const selEnd = active && typeof active.selectionEnd === 'number' ? active.selectionEnd : null;

  const tree = html`
    <div class="app-layout">
      ${renderTopbar()}
      <div class="shell">
        ${renderSidebar()}
        <main class="main-content">
          ${state.authError ? html`<div class="alert-banner alert-banner-amber" role="status">${state.authError}</div>` : null}
          ${renderMainView()}
        </main>
      </div>
      <span id="origin-hint" class="speedup-tip" popover="manual" role="tooltip"></span>
      ${renderModals()}
      ${state.toastMessage ? html`<div class="toast">${state.toastMessage}</div>` : null}
    </div>
  `;

  const focusSelector = samePage && focusId ? `[data-focus-id="${CSS.escape(focusId)}"]` : null;
  if (focusSelector) keepNumberInput(active, tree.querySelector(focusSelector));
  root.replaceChildren(tree);
  const usageFilter = root.querySelector('#usage-filter-form');
  if (usageFilter) validateFields(usageFilter, capabilityRules, state.usageFilter.touched);
  const poolEditor=root.querySelector('#pool-editor');
  if (poolEditor) {
    bindPoolFields(poolEditor, {
      displayName: value => !value.trim() ? 'Enter a pool display name.' :
        value.trim().length > 255 && 'Use 255 characters or fewer for the display name.',
      splitAheadWorkers: (value, form, field) => (!value || !field.validity.valid || !Number.isInteger(Number(value)))
        && 'Enter a whole number from 0 to 100.',
      minWorkers: workerLimitRule(0, 'maxWorkers'),
      maxWorkers: workerLimitRule(1, 'minWorkers'),
      ...capabilityRules,
    }, state.poolDraft.touched);
  }
  bindPoolFields(root.querySelector('#pool-key-editor'), {
    description: value => value.trim().length > 512 && 'Use 512 characters or fewer for the key description.',
  }, state.poolKeyTouched);

  if (focusSelector) {
    const nextInput = root.querySelector(focusSelector);
    if (nextInput) {
      nextInput.focus({ preventScroll: true });
      if (selStart !== null && typeof nextInput.setSelectionRange === 'function') {
        try {
          nextInput.setSelectionRange(selStart, selEnd);
        } catch (_) {
          // Ignore for input types without selection range
        }
      }
    }
  }
  for (const [key, [left, top]] of offsets) {
    root.querySelector(`[data-scroll-key="${CSS.escape(key)}"]`)?.scrollTo(left, top);
  }
  applyPendingLogView(root);
  if (samePage && (window.scrollX !== pageX || window.scrollY !== pageY)) {
    window.scrollTo(pageX, pageY);
  }
  renderedRoute = route;
}

function dashboardRoute() {
  if (suppressHashChange) return;
  const prevSid = state.selectedSessionId;
  if (!applyHashFromLocation()) changeView('overview');
  state.waterfallExpanded = false;
  refreshCurrentView();
  renderApp();
  if (state.view === 'session-detail'
      && state.selectedSessionId
      && (state.selectedSessionId !== prevSid || state.sessionDetail?.session?.sessionId !== state.selectedSessionId)) {
    loadSessionDetail(state.selectedSessionId, false);
  }
  if (state.view === 'history') loadHistory();
}

window.addEventListener('pagehide', () => {
  poolViewSeq++;
  if (state.poolSecret) {
    state.poolSecret = null;
    renderApp();
  }
});

window.addEventListener('keydown', e => {
  if (e.key === 'Escape') {
    const hint = document.querySelector('#origin-hint:popover-open');
    if (hint) {
      hint.hidePopover();
      return;
    }
  }
  const inspecting = state.selectedPartition || state.selectedTestExecution || state.historyRunDetails;
  if (e.key === 'Escape' && inspecting) {
    state.selectedPartition = null;
    resetTestExecution();
    state.linkedTestExecution = null;
    state.historyRunDetails = null;
    syncHash();
    renderApp();
    if (state.waterfallExpanded) document.querySelector('[data-focus-id="waterfall-toggle"]')?.focus();
  } else if (e.key === 'Escape' && state.waterfallExpanded) {
    toggleWaterfall();
  } else if (e.key === 'Tab' && state.waterfallExpanded && !inspecting) {
    const button = document.querySelector('.waterfall-expanded [data-focus-id="waterfall-toggle"]');
    const chart = document.querySelector('.waterfall-expanded .waterfall-scroll');
    if (button) {
      e.preventDefault();
      (document.activeElement === button && chart ? chart : button).focus();
    }
  }
});

function startDashboard() {
  if (dashboardActive) { dashboardRoute(); return; }
  dashboardActive = true;
  state.mobileMenuOpen = false;
  state.authError = '';
  applyHashFromLocation();
  if (state.view === 'session-detail' && state.selectedSessionId) {
    // A linked session can render before the dashboard's session and worker lists arrive.
    loadSessionDetail(state.selectedSessionId, false);
  }
  refreshCurrentView();
  renderApp();
  ensurePollingLoop();
  connectSse();
  refreshAll();
}

function stopDashboard() {
  dashboardActive = false;
  for (const dialog of document.querySelectorAll('body > dialog:is(.record-delete-dialog, .submission-dialog)')) {
    dialog.close();
    dialog.remove();
  }
  eventSource?.close();
  eventSource = null;
  clearInterval(pollTimer);
  clearTimeout(refreshTimer);
  refreshTimer = null;
  clearTimeout(detailTimer);
  clearTimeout(poolRefreshTimer);
  poolRefreshTimer = null;
  stopDemandRefresh();
  stopUsageRefresh();
  detailRequestSeq++;
  poolViewSeq++;
  state.poolSecret = null;
}

function settingsShell(path, panel) {
  state.mobileMenuOpen = false;
  return html`<div class="app-layout" data-settings-page=${path}>${renderTopbar()}
    <div class="shell">${renderSidebar(path)}<div class="settings-workspace">${panel}</div></div></div>`;
}

function publicHeader() {
  return html`<header class="topbar"><a class="brand" href="#overview">${citrusLogoSvg()}${brandWords()}</a>
    <button class="icon-btn" aria-label="Toggle dark or light theme" onClick=${toggleTheme}>${state.theme === 'light' ? '☾ Dark' : '☀ Light'}</button></header>`;
}

startNavigation(startDashboard, stopDashboard, settingsShell, publicHeader);
