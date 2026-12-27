import { jest } from '@jest/globals';

export function context(overrides = {}) {
  return {
    info: {registration: {enabled: true}, github: {enabled: true}},
    account: {email: 'owner@example.org', firstName: 'Ada', lastName: 'Lane', canChangePassword: true, authorities: ['ROLE_ADMIN']},
    api: jest.fn().mockResolvedValue(null), navigate: jest.fn(), signedIn: jest.fn(), signedOut: jest.fn(),
    refreshIdentity: jest.fn(), ...overrides,
  };
}
export const root = () => document.querySelector('#app');
export function value(name, text) { root().querySelector('[name="' + name + '"]').value = text; }
export async function submit() {
  root().querySelector('form').dispatchEvent(new Event('submit', {bubbles: true, cancelable: true}));
  await Promise.resolve();
  await Promise.resolve();
}
