/*
 * Copyright the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

// Turns the static architecture diagram into a step-by-step walkthrough of one distributed run.
// The SVG is fetched and inlined so its parts (data-part) can be highlighted; each step sends a
// packet along its arrows (data-path) and shows a caption. Without JavaScript the image stays static.

const STEPS = [
  {
    badge: '1', title: 'Open the session',
    text: 'Maven starts with distribution enabled. The extension opens one build session on the coordinator and records the project, Git branch, commit and changed files.',
    parts: ['host-session', 'co-rest', 'co-store'], flows: ['flow-session'],
  },
  {
    badge: '2', title: 'Upload missing blobs',
    text: 'The test classpath, the test runner and declared inputs are packaged as SHA-256 blobs. The build host asks which digests the coordinator lacks and uploads only those.',
    parts: ['host-blobs', 'co-blobs'], flows: ['flow-upload'],
  },
  {
    badge: '3', title: 'Submit work units',
    text: 'The JUnit LauncherInterceptor discovers the tests of each module and submits them as work units: test classes, methods or dynamic Citrus sources.',
    parts: ['host-submit', 'co-sched'], flows: ['flow-submit'],
  },
  {
    badge: '4', title: 'Schedule and assign',
    text: 'The scheduler packs work units into partitions using recorded durations, picks an idle worker whose capabilities match, checking pools by priority, and assigns the partition over the worker’s own WebSocket.',
    parts: ['co-sched', 'wk-exec', 'wk-caps'], flows: ['flow-assign'],
  },
  {
    badge: '5', title: 'Fetch blobs',
    text: 'The worker downloads only the digests missing from its local cache. A warm worker often needs nothing at all.',
    parts: ['co-blobs', 'wk-cache'], flows: ['flow-fetch'],
  },
  {
    badge: '6', title: 'Run and report',
    text: 'The partition runs in a forked JVM. Each test’s outcome, the endpoints it reported and its console output stream back. If heartbeats stop, the partition is requeued on another worker.',
    parts: ['wk-exec', 'wk-stream', 'co-hub'], flows: ['flow-results', 'flow-heartbeat'],
  },
  {
    badge: '7', title: 'Follow live events',
    text: 'The build host follows the session’s event stream and replays each result as a JUnit event, so Surefire and the build log see it at once. The Web UI shows the same events.',
    parts: ['co-hub', 'host-events', 'browser'], flows: ['flow-events', 'flow-browser'],
  },
  {
    badge: '8', title: 'Run local tests',
    text: '@LocalOnly tests, and partitions that could not be recovered, run on the build host. Their results are recorded with the rest of the session.',
    parts: ['host-local', 'co-store'], flows: ['flow-local'],
  },
  {
    badge: '9', title: 'Finish',
    text: 'The build host writes the usual TEST-*.xml reports, commits declared output files into the module and completes the session. Maven passes or fails as it would locally.',
    parts: ['host-reports', 'host-session', 'co-rest'], flows: ['flow-session'],
  },
  {
    badge: '+', title: 'On-demand workers',
    text: 'Optional: for an on-demand pool, the provisioning SPI asks a provider such as GitHub Actions to start workers. They connect like any other worker and leave when the work is done.',
    parts: ['co-spi', 'provider', 'wk-more'], flows: ['flow-provision', 'flow-start'],
  },
];

const STEP_MS = 5200;
const PACKET_MS = 1400;
const SVG_NS = 'http://www.w3.org/2000/svg';
const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)');

export async function enhanceFlowDiagrams(root = document) {
  for (const img of root.querySelectorAll('.ctd-diagram img[src$="architecture.svg"]')) {
    try {
      await enhance(img);
    } catch (error) {
      // Keep the static image when the SVG cannot be loaded or parsed.
      console.warn('Walkthrough unavailable:', error);
    }
  }
}

async function enhance(img) {
  const response = await fetch(img.getAttribute('src'));
  if (!response.ok) throw new Error(`HTTP ${response.status}`);
  const parsed = new DOMParser().parseFromString(await response.text(), 'image/svg+xml');
  const svg = parsed.documentElement;
  if (svg.nodeName !== 'svg') throw new Error('not an SVG document');
  svg.removeAttribute('width');
  svg.removeAttribute('height');
  svg.setAttribute('focusable', 'false');
  svg.classList.add('ctd-flow-svg');

  const figure = document.createElement('div');
  figure.className = 'ctd-flow';
  figure.append(document.importNode(svg, true));
  const target = img.closest('a') || img;
  target.replaceWith(figure);
  build(figure, figure.querySelector('svg'));
}

function build(figure, svg) {
  const parts = new Map([...svg.querySelectorAll('[data-part]')].map(el => [el.dataset.part, el]));
  const packets = document.createElementNS(SVG_NS, 'g');
  packets.setAttribute('class', 'ctd-flow-packets');
  svg.append(packets);

  const controls = document.createElement('div');
  controls.className = 'ctd-flow-controls';
  controls.innerHTML = `
    <div class="ctd-flow-bar">
      <button type="button" class="ctd-flow-btn" data-act="prev" aria-label="Previous step">‹</button>
      <button type="button" class="ctd-flow-btn ctd-flow-play" data-act="play" aria-label="Play walkthrough">
        <span aria-hidden="true">▶</span><span class="ctd-flow-play-label">Play</span>
      </button>
      <button type="button" class="ctd-flow-btn" data-act="next" aria-label="Next step">›</button>
      <ol class="ctd-flow-steps" aria-label="Steps"></ol>
      <button type="button" class="ctd-flow-btn ctd-flow-reset" data-act="reset">Overview</button>
    </div>
    <div class="ctd-flow-progress" aria-hidden="true"><span></span></div>
    <div class="ctd-flow-caption" aria-live="polite">
      <p class="ctd-flow-kicker">Walkthrough · ${STEPS.length} steps</p>
      <p class="ctd-flow-title">How a distributed run works</p>
      <p class="ctd-flow-text">Press <strong>Play</strong> to follow one Maven build from the first request to the last report, or pick a step. Keys: Space plays or pauses, the arrow keys move between steps.</p>
    </div>`;
  figure.append(controls);

  const list = controls.querySelector('.ctd-flow-steps');
  const stepButtons = STEPS.map((step, index) => {
    const item = document.createElement('li');
    const button = document.createElement('button');
    button.type = 'button';
    button.className = 'ctd-flow-step';
    button.textContent = step.badge;
    button.setAttribute('aria-label', `Step ${step.badge}: ${step.title}`);
    button.addEventListener('click', () => { pause(); show(index); });
    item.append(button);
    list.append(item);
    return button;
  });
  const playButton = controls.querySelector('[data-act="play"]');
  const progress = controls.querySelector('.ctd-flow-progress span');
  const kicker = controls.querySelector('.ctd-flow-kicker');
  const title = controls.querySelector('.ctd-flow-title');
  const text = controls.querySelector('.ctd-flow-text');

  let current = -1;
  let playing = false;
  let timer = 0;
  let stepStarted = 0;
  let frame = 0;

  function stopPackets() {
    cancelAnimationFrame(frame);
    frame = 0;
  }

  function clearPackets() {
    stopPackets();
    packets.replaceChildren();
  }

  function sendPackets(flowIds) {
    clearPackets();
    const routes = [];
    for (const id of flowIds) {
      const flow = parts.get(id);
      const path = flow?.querySelector('[data-path]');
      if (!path || typeof path.getTotalLength !== 'function') continue;
      const color = path.getAttribute('stroke') || '#f5921d';
      const dot = document.createElementNS(SVG_NS, 'circle');
      dot.setAttribute('r', '6');
      dot.setAttribute('fill', color);
      dot.setAttribute('class', 'ctd-flow-packet');
      dot.style.color = color;
      packets.append(dot);
      routes.push({ path, dot, length: path.getTotalLength() });
    }
    // Packets travel from the start of each path to its end, the direction its arrow points.
    const place = t => {
      for (const route of routes) {
        const point = route.path.getPointAtLength(route.length * t);
        route.dot.setAttribute('cx', point.x);
        route.dot.setAttribute('cy', point.y);
      }
    };
    if (reducedMotion.matches) { place(1); return; }
    const start = performance.now();
    const tick = now => {
      const elapsed = (now - start) % (PACKET_MS + 500);
      const t = Math.min(1, elapsed / PACKET_MS);
      place(1 - Math.pow(1 - t, 3));
      for (const route of routes) route.dot.style.opacity = elapsed > PACKET_MS ? '0' : '1';
      frame = requestAnimationFrame(tick);
    };
    frame = requestAnimationFrame(tick);
  }

  function show(index) {
    current = index;
    const step = STEPS[index];
    svg.classList.add('is-focused');
    const on = new Set([...step.parts, ...step.flows]);
    for (const [id, el] of parts) el.classList.toggle('is-on', on.has(id));
    for (const badge of svg.querySelectorAll('[data-badge]')) {
      badge.classList.toggle('is-current', badge.dataset.badge === step.badge);
    }
    sendPackets(step.flows);
    stepButtons.forEach((button, i) => {
      button.classList.toggle('is-done', i < index);
      if (i === index) button.setAttribute('aria-current', 'step');
      else button.removeAttribute('aria-current');
    });
    kicker.textContent = step.badge === '+' ? 'Optional' : `Step ${step.badge} of 9`;
    title.textContent = step.title;
    text.textContent = step.text;
    stepStarted = performance.now();
    progress.style.transition = 'none';
    progress.style.width = '0%';
    if (playing) schedule();
  }

  function overview() {
    pause();
    current = -1;
    clearPackets();
    svg.classList.remove('is-focused');
    for (const el of parts.values()) el.classList.remove('is-on');
    for (const badge of svg.querySelectorAll('[data-badge]')) badge.classList.remove('is-current');
    stepButtons.forEach(button => { button.classList.remove('is-done'); button.removeAttribute('aria-current'); });
    kicker.textContent = `Walkthrough · ${STEPS.length} steps`;
    title.textContent = 'How a distributed run works';
    text.textContent = 'Press Play to follow one Maven build from the first request to the last report, or pick a step.';
    progress.style.transition = 'none';
    progress.style.width = '0%';
  }

  function schedule() {
    clearTimeout(timer);
    // Animate the bar on the next frame so the reset to 0% is painted first.
    requestAnimationFrame(() => {
      progress.style.transition = `width ${STEP_MS}ms linear`;
      progress.style.width = '100%';
    });
    timer = setTimeout(() => {
      if (current < STEPS.length - 1) show(current + 1);
      else { pause(); progress.style.width = '100%'; }
    }, STEP_MS);
  }

  function setPlaying(value) {
    playing = value;
    playButton.querySelector('[aria-hidden]').textContent = value ? '❚❚' : '▶';
    playButton.querySelector('.ctd-flow-play-label').textContent = value ? 'Pause' : 'Play';
    playButton.setAttribute('aria-label', value ? 'Pause walkthrough' : 'Play walkthrough');
    figure.classList.toggle('is-playing', value);
  }

  function play() {
    setPlaying(true);
    if (current < 0 || current === STEPS.length - 1) show(0);
    else schedule();
  }

  function pause() {
    setPlaying(false);
    clearTimeout(timer);
    const elapsed = Math.min(1, (performance.now() - stepStarted) / STEP_MS);
    progress.style.transition = 'none';
    progress.style.width = current >= 0 ? `${Math.round(elapsed * 100)}%` : '0%';
  }

  function step(delta) {
    pause();
    const next = current < 0 ? (delta > 0 ? 0 : STEPS.length - 1) : current + delta;
    if (next >= 0 && next < STEPS.length) show(next);
  }

  controls.addEventListener('click', event => {
    const act = event.target.closest('[data-act]')?.dataset.act;
    if (act === 'play') (playing ? pause : play)();
    else if (act === 'prev') step(-1);
    else if (act === 'next') step(1);
    else if (act === 'reset') overview();
  });
  figure.tabIndex = -1;
  figure.addEventListener('keydown', event => {
    if (event.target.closest('input, textarea')) return;
    if (event.key === ' ' && !event.target.closest('button')) { event.preventDefault(); (playing ? pause : play)(); }
    else if (event.key === 'ArrowRight') { event.preventDefault(); step(1); }
    else if (event.key === 'ArrowLeft') { event.preventDefault(); step(-1); }
    else if (event.key === 'Escape') overview();
  });
  // Clicking the diagram itself plays or pauses, like a video.
  svg.addEventListener('click', () => (playing ? pause : play)());

  // Pause and stop the packets when the walkthrough scrolls out of view, so nothing animates unseen. A step shown
  // before it left the view sends its packets again when it comes back.
  new IntersectionObserver(entries => {
    if (entries[0].isIntersecting) {
      if (current >= 0 && !frame) sendPackets(STEPS[current].flows);
    } else {
      if (playing) pause();
      stopPackets();
    }
  }, { threshold: 0.2 }).observe(figure);
}
