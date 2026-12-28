import { html } from '../vendor/htm-mini.js';

const PAUSED_KEY = 'citrus.dist.login-animation-paused';
const LINK_LENGTH = 190;
const AREA_PER_NODE = 17_000;
const DELIVERED = '#10b981';

/** Nodes with their nearest neighbours, and messages that travel along the links. */
function createNetwork(width, height) {
  const count = Math.min(90, Math.round((width * height) / AREA_PER_NODE));
  const nodes = Array.from({ length: count }, () => ({
    x: Math.random() * width,
    y: Math.random() * height,
    depth: 0.35 + Math.random() * 0.65,
    phase: Math.random() * Math.PI * 2,
    glow: 0,
  }));
  const links = nodes.flatMap((from, index) =>
    nodes
      .slice(index + 1)
      .map(to => ({ from, to, length: Math.hypot(from.x - to.x, from.y - to.y) }))
      .filter(({ length }) => length < LINK_LENGTH)
      .sort((a, b) => a.length - b.length)
      .slice(0, 3),
  );
  const linksOf = node => links.filter(link => link.from === node || link.to === node);
  const send = from => {
    const [link] = linksOf(from).sort(() => Math.random() - 0.5);
    return link && { from, to: link.from === from ? link.to : link.from, length: link.length, travelled: 0 };
  };
  const anywhere = () => (links.length ? send(links[Math.floor(Math.random() * links.length)].from) : null);
  return { width, height, nodes, links, send, anywhere, messages: Array.from({ length: Math.ceil(count / 4) }, anywhere).filter(Boolean) };
}

function draw(context, network, { time, elapsed, color, pointer }) {
  const { width, height, nodes, links } = network;
  context.clearRect(0, 0, width, height);
  // Nearer nodes sway further, which gives the network depth.
  const place = ({ x, y, depth, phase }) => [
    x + Math.sin(time / 2600 + phase) * 9 * depth + pointer.x * 26 * depth,
    y + Math.cos(time / 3100 + phase) * 9 * depth + pointer.y * 26 * depth,
  ];

  context.strokeStyle = color;
  context.lineWidth = 1;
  for (const { from, to, length } of links) {
    context.globalAlpha = 0.24 * (1 - length / LINK_LENGTH) + 0.05;
    context.beginPath();
    context.moveTo(...place(from));
    context.lineTo(...place(to));
    context.stroke();
  }

  context.lineCap = 'round';
  network.messages = network.messages.map(message => {
    message.travelled += elapsed * 0.11;
    if (message.travelled >= message.length) {
      message.to.glow = 1;
      return network.send(message.to) ?? network.anywhere();
    }
    const [fromX, fromY] = place(message.from);
    const [toX, toY] = place(message.to);
    const at = message.travelled / message.length;
    const tail = Math.max(0, at - 34 / message.length);
    const point = share => [fromX + (toX - fromX) * share, fromY + (toY - fromY) * share];
    const trail = context.createLinearGradient(...point(tail), ...point(at));
    trail.addColorStop(0, 'transparent');
    trail.addColorStop(1, color);
    context.globalAlpha = 0.95;
    context.strokeStyle = trail;
    context.lineWidth = 2.2;
    context.beginPath();
    context.moveTo(...point(tail));
    context.lineTo(...point(at));
    context.stroke();
    return message;
  });

  for (const node of nodes) {
    const [x, y] = place(node);
    const size = 1.5 + node.depth * 1.8;
    if (node.glow > 0) {
      context.globalAlpha = node.glow * 0.55;
      context.strokeStyle = DELIVERED;
      context.lineWidth = 1.5;
      context.beginPath();
      context.arc(x, y, size + (1 - node.glow) * 20, 0, Math.PI * 2);
      context.stroke();
      node.glow = Math.max(0, node.glow - elapsed / 900);
    }
    context.globalAlpha = 0.3 + node.depth * 0.45;
    context.fillStyle = node.glow > 0 ? DELIVERED : color;
    context.fillRect(x - size, y - size, size * 2, size * 2);
  }
}

function readPaused() {
  try {
    return localStorage.getItem(PAUSED_KEY) === 'true';
  } catch {
    return false;
  }
}

function writePaused(paused) {
  try {
    localStorage.setItem(PAUSED_KEY, String(paused));
  } catch {
    // Blocked or full storage: the choice lasts until the page is left.
  }
}

/**
 * Adds the moving background of the login page. It stands still for people who prefer reduced motion,
 * and releases itself once the router has replaced the page.
 */
export function addBackdrop(root) {
  const canvas = html`<canvas class="backdrop" aria-hidden="true"></canvas>`;
  const context = canvas.getContext('2d');
  if (!context) return;
  const button = html`<button class="backdrop-toggle" type="button" onClick=${toggle}></button>`;
  const preference = matchMedia('(prefers-reduced-motion: reduce)');
  const target = { x: 0, y: 0 };
  const pointer = { x: 0, y: 0 };
  let paused = readPaused();
  let still;
  let network;
  let last;
  let frame;

  const paint = (time, elapsed) =>
    draw(context, network, { time, elapsed, color: getComputedStyle(canvas).color, pointer });
  const paintStill = () => still && paint(0, 0);

  function step(time) {
    if (!canvas.isConnected) return release();
    const elapsed = Math.min(50, Math.max(0, time - last)); // A hidden tab must not cause a jump.
    last = time;
    pointer.x += (target.x - pointer.x) * 0.04;
    pointer.y += (target.y - pointer.y) * 0.04;
    paint(time, elapsed);
    frame = requestAnimationFrame(step);
  }

  function resize() {
    // A removed canvas is reported as a change of size, also while the animation is paused.
    if (!canvas.isConnected) return release();
    const { clientWidth: width, clientHeight: height } = canvas;
    const scale = Math.min(2, devicePixelRatio);
    canvas.width = width * scale;
    canvas.height = height * scale;
    context.setTransform(scale, 0, 0, scale, 0, 0);
    if (network?.width !== width || network?.height !== height) network = createNetwork(width, height);
    paintStill();
  }

  function onPointerMove(event) {
    target.x = event.clientX / innerWidth - 0.5;
    target.y = event.clientY / innerHeight - 0.5;
  }

  function update() {
    still = paused || preference.matches;
    button.hidden = preference.matches;
    button.textContent = (paused ? 'Play' : 'Pause') + ' animation';
    cancelAnimationFrame(frame);
    removeEventListener('pointermove', onPointerMove);
    if (still) return paintStill();
    last = performance.now();
    addEventListener('pointermove', onPointerMove);
    frame = requestAnimationFrame(step);
  }

  function toggle() {
    paused = !paused;
    writePaused(paused);
    update();
  }

  const size = new ResizeObserver(resize);
  const theme = new MutationObserver(paintStill);
  function release() {
    cancelAnimationFrame(frame);
    size.disconnect();
    theme.disconnect();
    preference.removeEventListener('change', update);
    removeEventListener('pointermove', onPointerMove);
  }

  root.prepend(canvas);
  root.append(button);
  resize();
  update();
  size.observe(canvas);
  theme.observe(document.documentElement, { attributeFilter: ['data-theme'] });
  preference.addEventListener('change', update);
}
