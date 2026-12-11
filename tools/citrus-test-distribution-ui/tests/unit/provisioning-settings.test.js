import { draftBinding, editable, editor, fieldError } from '../../src/main/resources/META-INF/resources/dist-ui/provisioning/settings.js';
import { originLabel } from '../../src/main/resources/META-INF/resources/dist-ui/provisioning/origins.js';
import { html } from '../../src/main/resources/META-INF/resources/dist-ui/vendor/htm-mini.js';

const provider = {id:'farm',displayName:'Test farm',version:1,fields:[
  {key:'account',label:'Account',control:'credential-reference',required:true,help:'Account alias'}
]};

// Stands in for the dashboard's chip editor: it shows the capabilities it was given.
const capabilities = (binding, reset, attrs) => html`<input ...${attrs} type="text"
  value=${Object.entries(binding.capabilities).map(([key, value]) => key + '=' + value).join(',')}/>`;

function render(state) {
  let root;
  const redraw = () => { root = editor(state, [provider], redraw, ()=>{}, ()=>{}, null, ()=>{}, capabilities); };
  redraw();
  return () => root;
}

test('restores saved settings and associates permission diagnostics with their fields', () => {
  const binding = draftBinding(provider, {revision:2,configuration:{settings:{account:'staging'},maxConcurrentWorkers:3}});
  const root = render({binding,errors:{account:'Permission unverified'}})();
  const field = root.querySelector('input[name=account]');
  expect(field.value).toBe('staging');
  expect(root.querySelector('#'+field.getAttribute('aria-describedby')).textContent).toContain('Permission unverified');
  expect(binding.expectedRevision).toBe(2);
  expect(editable({...provider,fields:[{control:'new-control',required:true}]})).toBe(false);
  expect(editable({...provider,version:2})).toBe(false);
});

test('defaults to one execution slot and edits a saved two-slot pool', () => {
  expect(draftBinding(provider).maxSlotsPerWorker).toBe(1);
  const binding = draftBinding(provider, {configuration:{settings:{maxSlotsPerWorker:'2'}}});
  const root = render({binding})();
  const select = root.querySelector('select[name=maxSlotsPerWorker]');
  expect(select.value).toBe('2');
  select.value = '1';
  select.dispatchEvent(new Event('change'));
  expect(binding.maxSlotsPerWorker).toBe(1);
});

test('replaces the runner profile with capabilities and a test sandbox', () => {
  const binding = draftBinding(provider, {}, {team:'payments'});
  expect(binding).not.toHaveProperty('runnerProfile');
  expect(binding.capabilities).toEqual({team:'payments'});
  expect(binding.testSandbox).toEqual({docker:'off', network:'none', memoryMb:4096, dockerMemoryMb:6144, pidsLimit:512, tmpMb:3072});
  const root = render({binding})();
  expect(root.querySelector('select[name=runnerProfile]')).toBeNull();
  const capabilityField = root.querySelector('input[name=capabilities]');
  expect(capabilityField.value).toBe('team=payments');
  expect(root.querySelector('label[for="' + capabilityField.id + '"]').textContent).toBe('Worker capabilities');
  const sandbox = [...root.querySelectorAll('fieldset')].find(set => set.querySelector('legend').textContent === 'Test sandbox');
  expect(sandbox.querySelector('select[name="testSandbox.docker"]').value).toBe('off');
  expect(sandbox.querySelector('select[name="testSandbox.network"]').value).toBe('none');
  for (const [name, min, max, value] of [['memoryMb', 512, 65536, 4096], ['dockerMemoryMb', 512, 65536, 6144],
    ['pidsLimit', 64, 32768, 512], ['tmpMb', 256, 65536, 3072]]) {
    const input = sandbox.querySelector('input[name="testSandbox.' + name + '"]');
    expect(input.type).toBe('number');
    expect([input.min, input.max, input.value]).toEqual([String(min), String(max), String(value)]);
    expect(root.querySelector('#' + input.getAttribute('aria-describedby')).textContent).not.toBe('');
  }
  const memory = sandbox.querySelector('input[name="testSandbox.memoryMb"]');
  memory.value = '8192';
  memory.dispatchEvent(new Event('input'));
  expect(binding.testSandbox.memoryMb).toBe(8192);
});

test('turning Docker on adds the docker capability and forces outbound', () => {
  const state = {binding: draftBinding(provider, {}, {team:'payments'})};
  const root = render(state);
  const docker = () => root().querySelector('select[name="testSandbox.docker"]');
  const network = () => root().querySelector('select[name="testSandbox.network"]');
  docker().value = 'isolated';
  docker().dispatchEvent(new Event('change'));
  expect(state.binding.capabilities).toEqual({team:'payments', docker:'true'});
  expect(state.binding.testSandbox.network).toBe('outbound');
  expect(network().value).toBe('outbound');
  expect(network().disabled).toBe(true);
  expect(root().querySelector('#' + network().getAttribute('aria-describedby')).textContent)
    .toMatch(/tests with Docker always have network access/i);
  docker().value = 'off';
  docker().dispatchEvent(new Event('change'));
  expect(state.binding.capabilities).toEqual({team:'payments'});
  expect(state.binding.testSandbox.network).toBe('none');
  expect(network().disabled).toBe(false);
});

test('restores saved capabilities and sandbox', () => {
  const binding = draftBinding(provider, {configuration:{capabilities:{team:'payments'}, testSandbox:{docker:'off', memoryMb:6144}}},
    {ignored:'true'});
  expect(binding.capabilities.team).toBe('payments');
  expect(binding.capabilities).not.toHaveProperty('ignored');
  expect(binding.testSandbox.memoryMb).toBe(6144);
  expect(binding.testSandbox.pidsLimit).toBe(512);
});

test('associates server rejections with the capability and test sandbox fields', () => {
  expect(fieldError('jdk and citrus.workspace.* are reported by the worker image; remove jdk')).toBe('capabilities');
  expect(fieldError('Turn on Docker for tests to declare docker')).toBe('capabilities');
  expect(fieldError('Declare docker when Docker for tests is on')).toBe('capabilities');
  expect(fieldError('docker must be true')).toBe('capabilities');
  expect(fieldError('memoryMb=8192 exceeds the test sandbox memory (4096 MB)')).toBe('capabilities');
  expect(fieldError("Invalid capability key 'a b'")).toBe('capabilities');
  expect(fieldError('testSandbox.pidsLimit must be between 64 and 32768')).toBe('testSandbox.pidsLimit');
  expect(fieldError('Invalid provider settings: {}')).toBeNull();
  const binding = draftBinding(provider);
  const root = render({binding, errors:{'testSandbox.pidsLimit':'testSandbox.pidsLimit must be between 64 and 32768'}})();
  const pids = root.querySelector('input[name="testSandbox.pidsLimit"]');
  expect(pids.getAttribute('aria-invalid')).toBe('true');
  expect(root.querySelector('#' + pids.getAttribute('aria-describedby')).textContent).toContain('between 64 and 32768');
});

test('associates the one-partition rule of Docker for tests with the slots per worker field', () => {
  const message = 'Docker for tests runs one partition per worker; set slots per worker to 1';
  expect(fieldError(message)).toBe('maxSlotsPerWorker');
  expect(fieldError('maxSlotsPerWorker must be 1 or 2')).toBe('maxSlotsPerWorker');
  const binding = draftBinding(provider);
  const root = render({binding, errors:{maxSlotsPerWorker:message}})();
  const slots = root.querySelector('select[name="maxSlotsPerWorker"]');
  expect(slots.getAttribute('aria-invalid')).toBe('true');
  expect(root.querySelector('#' + slots.getAttribute('aria-describedby')).textContent).toContain('one partition per worker');
});

test('reports the origins recorded with the observation', () => {
  expect(originLabel([null])).toBe('Unknown');
  expect(originLabel(['github-actions','local'])).toBe('Mixed origins');
  expect(originLabel(['local',null])).toBe('Origin incomplete');
  expect(originLabel(['github-actions'])).toBe('GitHub Actions');
});
