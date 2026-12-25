export default {
  testEnvironment: '<rootDir>/tests/unit/jsdom-environment.js',
  testMatch: ['<rootDir>/tests/unit/**/*.test.js'],
  setupFilesAfterEnv: ['<rootDir>/tests/unit/setup.js'],
  clearMocks: true,
  restoreMocks: true,
  transform: {},
};
