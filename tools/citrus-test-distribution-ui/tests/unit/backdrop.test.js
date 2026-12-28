import { jest } from '@jest/globals';
import { mount } from '../../src/main/resources/META-INF/resources/dist-ui/auth/login.js';
import { context, root } from './screen.js';

const PAUSED_KEY = 'citrus.dist.login-animation-paused';
let painted, observers, preference;

beforeEach(() => {
  painted = jest.fn();
  observers = [];
  preference = Object.assign(new EventTarget(), { matches: false });
  const gradient = { addColorStop() {} };
  const drawing = new Proxy({ clearRect: painted, createLinearGradient: () => gradient }, {
    get: (known, name) => known[name] ?? (() => {}),
  });
  jest.spyOn(HTMLCanvasElement.prototype, 'getContext').mockReturnValue(drawing);
  jest.spyOn(HTMLElement.prototype, 'clientWidth', 'get').mockReturnValue(1200);
  jest.spyOn(HTMLElement.prototype, 'clientHeight', 'get').mockReturnValue(800);
  window.matchMedia = () => preference;
  window.ResizeObserver = class {
    constructor(notify) { this.notify = notify; this.disconnect = jest.fn(); observers.push(this); }
    observe() {}
  };
});
afterEach(() => {
  delete window.matchMedia;
  delete window.ResizeObserver;
});

const toggle = () => root().querySelector('.backdrop-toggle');
function paintsIn(ms) {
  painted.mockClear();
  jest.advanceTimersByTime(ms);
  return painted.mock.calls.length;
}

test('the login page moves behind the form and can be paused and resumed', () => {
  mount(root(), context());
  expect(root().querySelector('canvas.backdrop').getAttribute('aria-hidden')).toBe('true');
  expect(paintsIn(500)).toBeGreaterThan(5);
  expect(toggle().textContent).toBe('Pause animation');
  toggle().click();
  expect(toggle().textContent).toBe('Play animation');
  expect(localStorage.getItem(PAUSED_KEY)).toBe('true');
  expect(paintsIn(500)).toBe(0);
  toggle().click();
  expect(localStorage.getItem(PAUSED_KEY)).toBe('false');
  expect(paintsIn(500)).toBeGreaterThan(5);
});

test('a paused animation stays paused on the next visit and still shows the network', () => {
  localStorage.setItem(PAUSED_KEY, 'true');
  mount(root(), context());
  expect(painted).toHaveBeenCalled();
  expect(toggle().textContent).toBe('Play animation');
  expect(paintsIn(500)).toBe(0);
});

test('the animation follows the reduced motion preference and then offers no toggle', () => {
  preference.matches = true;
  mount(root(), context());
  expect(painted).toHaveBeenCalled();
  expect(toggle().hidden).toBe(true);
  expect(paintsIn(500)).toBe(0);
  preference.matches = false;
  preference.dispatchEvent(new Event('change'));
  expect(toggle().hidden).toBe(false);
  expect(paintsIn(500)).toBeGreaterThan(5);
});

test.each(['false', 'true'])('leaving the login page releases the animation (paused: %s)', paused => {
  localStorage.setItem(PAUSED_KEY, paused);
  mount(root(), context());
  root().replaceChildren();
  observers[0].notify(); // The browser reports the removed canvas as a change of size.
  expect(observers[0].disconnect).toHaveBeenCalled();
  expect(paintsIn(500)).toBe(0);
  preference.dispatchEvent(new Event('change'));
  expect(paintsIn(500)).toBe(0);
});

test('sign-in works without a drawing context', () => {
  HTMLCanvasElement.prototype.getContext.mockReturnValue(null);
  mount(root(), context());
  expect(root().querySelector('canvas')).toBeNull();
  expect(toggle()).toBeNull();
  expect(root().querySelector('form')).not.toBeNull();
});
