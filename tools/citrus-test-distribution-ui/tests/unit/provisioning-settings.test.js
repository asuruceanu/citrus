import { draftBinding, editable, editor } from '../../src/main/resources/META-INF/resources/dist-ui/provisioning/settings.js';
import { originLabel } from '../../src/main/resources/META-INF/resources/dist-ui/provisioning/origins.js';

const provider = {id:'farm',displayName:'Test farm',version:1,profiles:{small:{}},fields:[
  {key:'account',label:'Account',control:'credential-reference',required:true,help:'Account alias'}
]};

test('restores saved settings and associates permission diagnostics with their fields', () => {
  const binding = draftBinding(provider, {revision:2,configuration:{settings:{account:'staging'},maxConcurrentWorkers:3}});
  const current = {binding,errors:{account:'Permission unverified'}};
  const root = editor(current,[provider],()=>{},()=>{},()=>{});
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
  const root = editor({binding},[provider],()=>{},()=>{},()=>{});
  const select = root.querySelector('select[name=maxSlotsPerWorker]');
  expect(select.value).toBe('2');
  select.value = '1';
  select.dispatchEvent(new Event('change'));
  expect(binding.maxSlotsPerWorker).toBe(1);
});

test('defaults to the standard profile and restores an explicitly selected Docker profile', () => {
  const github = {...provider, profiles:{'linux-jdk21-docker':{}, 'linux-jdk21':{}}};
  expect(draftBinding(github).runnerProfile).toBe('linux-jdk21');
  const stored = {configuration:{runnerProfile:'linux-jdk21-docker'}};
  const binding = draftBinding(github, stored);
  const root = editor({binding}, [github], ()=>{}, ()=>{}, ()=>{});
  expect(root.querySelector('select[name=runnerProfile]').value).toBe('linux-jdk21-docker');
});

test('reports the origins recorded with the observation', () => {
  expect(originLabel([null])).toBe('Unknown');
  expect(originLabel(['github-actions','local'])).toBe('Mixed origins');
  expect(originLabel(['local',null])).toBe('Origin incomplete');
  expect(originLabel(['github-actions'])).toBe('GitHub Actions');
});
