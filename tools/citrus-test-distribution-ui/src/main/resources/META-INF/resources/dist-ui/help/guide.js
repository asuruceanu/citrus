import { dashboardTheme, STORAGE_THEME_KEY } from '../theme.js';
import { enhanceFlowDiagrams } from './flow-player.js';

function applyTheme() {
  document.documentElement.dataset.theme = dashboardTheme();
}

applyTheme();
window.addEventListener('storage', event => {
  if (event.key === STORAGE_THEME_KEY || event.key === null) applyTheme();
});
window.addEventListener('pageshow', applyTheme);
enhanceFlowDiagrams();

const nav = document.getElementById('toc');
nav.setAttribute('role', 'navigation');
nav.setAttribute('aria-label', 'Manual sections');
const list = nav.querySelector('.sectlevel1');
list.id = 'guide-sections';
const menu = document.createElement('button');
menu.type = 'button';
menu.className = 'guide-menu';
menu.textContent = 'Sections';
menu.setAttribute('aria-label', 'Manual sections');
menu.setAttribute('aria-controls', list.id);
menu.setAttribute('aria-expanded', 'false');
nav.insertBefore(menu, list);
nav.dataset.enhanced = 'true';

const mobile = window.matchMedia('(max-width: 767px)');
let active = null;
function setMenu(open) {
  menu.setAttribute('aria-expanded', String(open));
  list.hidden = mobile.matches && !open;
  if (open) revealActive();
}
setMenu(false);
mobile.addEventListener('change', () => setMenu(false));
menu.addEventListener('click', () => setMenu(menu.getAttribute('aria-expanded') !== 'true'));
document.addEventListener('keydown', event => {
  if (event.key === 'Escape' && mobile.matches && !list.hidden) {
    setMenu(false);
    menu.focus();
  }
});

// Keep the generated table of contents authoritative for link text, nesting and destinations.
const links = Array.from(list.querySelectorAll('a[href^="#"]'));
// Match the dashboard's navigation glyphs where a manual topic describes the same screen.
const DOCUMENT_ICON = 'M5 3h10l4 4v14H5z M14 3v5h5 M8 12h8 M8 16h5';
const icons = {
  'overview': 'M3 3h7v7H3z M14 3h7v7h-7z M3 14h7v7H3z M14 14h7v7h-7z',
  'build-sessions': 'M4 4h16v16H4z M8 9h8 M8 15h8',
  'session-waterfall': 'M3 4v16h18 M6 7h6 M10 11h7 M15 15h5',
  'historical-usage': 'M12 3a9 9 0 1 0 9 9h-9z M15 3.5a8 8 0 0 1 5.5 5.5H15z',
  'workers': 'M3 4h18v6H3z M3 14h18v6H3z M6.5 7h1 M6.5 17h1',
  'worker-pools': 'M8 3h8v5H8z M12 8v4 M6 16v-4h12v4 M3 16h6v5H3z M15 16h6v5h-6z',
  'test-history-flakiness': 'M3 12h4l3-8 4 16 3-8h4',
};
// Second-level topics get a glyph; third-level ones only when they name a dashboard screen.
for (const link of list.querySelectorAll('.sectlevel2 > li > a, .sectlevel3 a')) {
  const d = icons[link.hash.slice(1)] || (link.closest('.sectlevel3') ? null : DOCUMENT_ICON);
  if (!d) continue;
  const svg = document.createElementNS('http://www.w3.org/2000/svg', 'svg');
  svg.setAttribute('viewBox', '0 0 24 24');
  svg.setAttribute('aria-hidden', 'true');
  const path = document.createElementNS(svg.namespaceURI, 'path');
  path.setAttribute('d', d);
  path.setAttribute('fill', 'none');
  path.setAttribute('stroke', 'currentColor');
  path.setAttribute('stroke-width', '1.7');
  path.setAttribute('stroke-linejoin', 'round');
  path.setAttribute('stroke-linecap', 'round');
  svg.append(path);
  link.prepend(svg);
}

// Long property and variable names in tables wrap at their separators (. _ - /) rather than mid-word.
const SEPARATORS = /([._\-/])/;
for (const code of document.querySelectorAll('#content table.tableblock code')) {
  if (code.textContent.length < 12) continue;
  const walker = document.createTreeWalker(code, NodeFilter.SHOW_TEXT);
  const texts = [];
  while (walker.nextNode()) texts.push(walker.currentNode);
  for (const text of texts) {
    const parts = text.data.split(SEPARATORS);
    if (parts.length < 2) continue;
    const fragment = document.createDocumentFragment();
    for (const part of parts) {
      if (!part) continue;
      fragment.append(part);
      if (SEPARATORS.test(part) && part.length === 1) fragment.append(document.createElement('wbr'));
    }
    text.replaceWith(fragment);
  }
}

const sections = links.map(link => document.getElementById(link.hash.slice(1)));
function revealActive() {
  if (!active || list.hidden) return;
  const item = active.getBoundingClientRect();
  const viewport = list.getBoundingClientRect();
  if (item.top < viewport.top) list.scrollTop += item.top - viewport.top;
  else if (item.bottom > viewport.bottom) list.scrollTop += item.bottom - viewport.bottom;
}

function mark(link) {
  if (active === link) return;
  active?.removeAttribute('aria-current');
  active = link;
  active?.setAttribute('aria-current', 'location');
  if (!mobile.matches) revealActive();
}

function followScroll() {
  const top = mobile.matches ? menu.getBoundingClientRect().bottom + 28 : 36;
  let current = null;
  for (let i = 0; i < sections.length; i++) {
    if (sections[i].getBoundingClientRect().top > top) break;
    current = links[i];
  }
  if (Math.ceil(window.scrollY + window.innerHeight) >= document.documentElement.scrollHeight) {
    current = links.at(-1);
  }
  mark(current);
}

let frame = 0;
window.addEventListener('scroll', () => {
  if (frame) return;
  frame = requestAnimationFrame(() => {
    frame = 0;
    followScroll();
  });
}, { passive: true });

list.addEventListener('click', event => {
  const link = event.target.closest('a');
  if (!link || event.ctrlKey || event.metaKey || event.shiftKey || event.altKey) return;
  mark(link);
  if (mobile.matches) {
    setMenu(false);
    const heading = document.getElementById(link.hash.slice(1));
    heading.tabIndex = -1;
    heading.focus({ preventScroll: true });
  }
});
function followHash() {
  const target = links.find(link => link.hash === location.hash);
  if (target) mark(target);
  else followScroll();
}
window.addEventListener('hashchange', followHash);
followHash();
