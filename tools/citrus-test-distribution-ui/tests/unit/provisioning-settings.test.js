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

test('provisioning has capabilities and no test sandbox', () => {
  const binding = draftBinding(provider, {}, {team:'payments'});
  expect(binding).not.toHaveProperty('runnerProfile');
  expect(binding.capabilities).toEqual({team:'payments'});
  expect(binding).not.toHaveProperty('testSandbox');
  const root = render({binding})();
  expect(root.querySelector('select[name=runnerProfile]')).toBeNull();
  const capabilityField = root.querySelector('input[name=capabilities]');
  expect(capabilityField.value).toBe('team=payments');
  expect(root.querySelector('label[for="' + capabilityField.id + '"]').textContent).toBe('Worker capabilities');
  expect(root.querySelector('#' + capabilityField.getAttribute('aria-describedby')).textContent)
    .toContain("The worker image reports jdk and citrus.workspace.* itself. Declare docker when the workers' launcher provides Docker.");
  expect([...root.querySelectorAll('legend')].map(legend => legend.textContent)).toEqual(['Provider connection', 'Worker limits']);
  expect(root.querySelector('[name^="testSandbox."]')).toBeNull();
  expect(root.textContent).not.toMatch(/Docker for tests/);
});

test('ignores a legacy test sandbox and does not send it back', () => {
  const binding = draftBinding(provider, {configuration:{capabilities:{docker:'true'}, testSandbox:{docker:'isolated'}}});
  expect(binding.capabilities).toEqual({docker:'true'});
  expect(binding).not.toHaveProperty('testSandbox');
  // A binding that still carries a legacy sandbox: the provider-change rebuild must be what drops it.
  const state = {binding: {...draftBinding(provider, {}), testSandbox:{docker:'isolated'}}};
  expect(state.binding).toHaveProperty('testSandbox');
  const root = render(state);
  const select = root().querySelector('select[name=providerId]');
  expect(select).not.toBeNull();
  select.dispatchEvent(new Event('change'));
  expect(state.binding).not.toHaveProperty('testSandbox');
});

test('two slots stay selectable with the docker capability', () => {
  const binding = draftBinding(provider, {configuration:{capabilities:{docker:'true'}, settings:{maxSlotsPerWorker:'2'}}});
  const root = render({binding, errors:{}})();
  const slots = root.querySelector('select[name="maxSlotsPerWorker"]');
  expect([...slots.options].map(option => option.value)).toEqual(['1', '2']);
  expect(slots.value).toBe('2');
  expect(slots.hasAttribute('aria-invalid')).toBe(false);
  expect(binding.capabilities).toEqual({docker:'true'});
});

test('restores saved capabilities', () => {
  const binding = draftBinding(provider, {configuration:{capabilities:{team:'payments'}}}, {ignored:'true'});
  expect(binding.capabilities).toEqual({team:'payments'});
});

test('associates server rejections with the capability field', () => {
  expect(fieldError('jdk and citrus.workspace.* are reported by the worker image; remove jdk')).toBe('capabilities');
  expect(fieldError("Invalid capability key 'a b'")).toBe('capabilities');
  expect(fieldError('Invalid provider settings: {}')).toBeNull();
  expect(fieldError('testSandbox.pidsLimit must be between 64 and 32768')).toBeNull();
});

test('associates the slots rejection with the slots per worker field', () => {
  const message = 'maxSlotsPerWorker must be 1 or 2';
  expect(fieldError(message)).toBe('maxSlotsPerWorker');
  const binding = draftBinding(provider);
  const root = render({binding, errors:{maxSlotsPerWorker:message}})();
  const slots = root.querySelector('select[name="maxSlotsPerWorker"]');
  expect(slots.getAttribute('aria-invalid')).toBe('true');
  expect(root.querySelector('#' + slots.getAttribute('aria-describedby')).textContent).toContain('must be 1 or 2');
});

test('reports the origins recorded with the observation', () => {
  expect(originLabel([null])).toBe('Unknown');
  expect(originLabel(['github-actions','local'])).toBe('Mixed origins');
  expect(originLabel(['local',null])).toBe('Origin incomplete');
  expect(originLabel(['github-actions'])).toBe('GitHub Actions');
});
