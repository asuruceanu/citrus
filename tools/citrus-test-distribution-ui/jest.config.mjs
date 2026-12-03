export default {
  testEnvironment: 'jsdom',
  testMatch: ['<rootDir>/tests/unit/**/*.test.js'],
  setupFilesAfterEnv: ['<rootDir>/tests/unit/setup.js'],
  clearMocks: true,
  restoreMocks: true,
  transform: {},
};
