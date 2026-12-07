// jest-environment-jsdom pins jsdom 26, which depends on the deprecated whatwg-encoding package.
// This follows Jest's documented way to run a newer jsdom.
import JSDOMEnvironment from '@jest/environment-jsdom-abstract';
import * as jsdom from 'jsdom';

export default class extends JSDOMEnvironment {
  constructor(config, context) {
    super(config, context, jsdom);
  }
}
