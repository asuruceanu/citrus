import { countedResults, runLabel } from '../../src/main/resources/META-INF/resources/dist-ui/test-results.js';

const suite = '[engine:junit-jupiter]/[class:pkg.A]';
const result = (name, status, rerun = 0, attempt = 1) => ({
  workUnitKey: 'pkg.A', className: 'pkg.A', testName: name, uniqueId: `${suite}/[method:${name}()]`, status, rerun, attempt,
});
const setup = (status, rerun = 0) => ({ ...result('A', status, rerun), uniqueId: suite });
const outcomes = tests => countedResults(tests).map(t => `${t.testName} ${t.status}`);

test('a passed rerun replaces the failure', () => {
  expect(outcomes([result('one', 'FAILED', 0, 2), result('one', 'PASSED', 1)])).toEqual(['one PASSED']);
});

test('a test that fails every rerun stays failed', () => {
  expect(outcomes([result('one', 'FAILED'), result('one', 'FAILED', 1)])).toEqual(['one FAILED']);
});

test('one success is enough when a rerun fails', () => {
  expect(outcomes([result('one', 'PASSED'), result('one', 'FAILED', 1)])).toEqual(['one PASSED']);
});

test('the last attempt of a retried partition counts', () => {
  expect(outcomes([result('one', 'PASSED'), result('one', 'FAILED', 0, 2)])).toEqual(['one FAILED']);
});

test('tests that run in a rerun replace the failed setup of their class', () => {
  expect(outcomes([setup('FAILED'), result('one', 'PASSED', 1)])).toEqual(['one PASSED']);
  expect(outcomes([setup('FAILED'), result('one', 'PASSED', 1), setup('FAILED', 1)])).toEqual(['one PASSED', 'A FAILED']);
  expect(outcomes([result('one', 'PASSED'), setup('FAILED')])).toEqual(['one PASSED', 'A FAILED']);
});

test('a rerun of one share replaces the failed factory of every share', () => {
  const factory = `${suite}/[test-factory:f()]`;
  const share = (n, name, uniqueId, status, rerun) => ({ ...result(name, status, rerun), workUnitKey: `pkg.A#f[${n}/2]`, uniqueId });
  const failed = [share(1, 'f', factory, 'FAILED', 0), share(2, 'f', factory, 'FAILED', 0)];
  const passed = share(1, 'a', `${factory}/[dynamic-test:#1]`, 'PASSED', 1);
  expect(outcomes([...failed, passed])).toEqual(['a PASSED']);
  expect(outcomes([...failed, passed, share(2, 'f', factory, 'FAILED', 1)])).toEqual(['a PASSED', 'f FAILED']);
});

test('a late failure of an earlier run does not return to the class', () => {
  expect(outcomes([setup('FAILED'), result('one', 'PASSED', 1), setup('FAILED')])).toEqual(['one PASSED']);
});

test('an earlier success counts when a retried rerun fails', () => {
  expect(outcomes([result('one', 'PASSED'), result('one', 'PASSED', 1), result('one', 'FAILED', 1, 2)])).toEqual(['one PASSED']);
  expect(outcomes([result('one', 'PASSED', 1), result('one', 'FAILED', 1, 2)])).toEqual(['one FAILED']);
});

test('names attempts and reruns', () => {
  expect(runLabel({ attempt: 2 })).toBe('#2');
  expect(runLabel({ attempt: 1, rerun: 1 })).toBe('rerun 1');
  expect(runLabel({ attempt: 2, rerun: 1 })).toBe('rerun 1 #2');
});
