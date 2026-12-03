import { jest } from '@jest/globals';

beforeEach(() => {
  document.body.innerHTML = '<div id="app"></div>';
  localStorage.clear();
  sessionStorage.clear();
  history.replaceState(null, '', '/ui/index.html');
  jest.useFakeTimers();
});
afterEach(() => {
  jest.clearAllTimers();
  jest.useRealTimers();
});

// jsdom does not implement the native dialog lifecycle.
HTMLDialogElement.prototype.showModal = function() { this.open=true; };
HTMLDialogElement.prototype.close = function() { this.open=false; this.dispatchEvent(new Event('close')); };
