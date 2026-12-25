import { jest } from '@jest/globals';
import { openPicker } from '../../src/main/resources/META-INF/resources/dist-ui/search-picker.js';

test('Enter after an unmatched search preserves the current project until a choice is highlighted', () => {
  Element.prototype.scrollIntoView = jest.fn();
  const select = jest.fn();
  openPicker({
    trigger: 'project', title: 'Projects', prompt: 'Search projects', selected: 'ctd',
    options: [
      { key: '', label: 'All projects', pinned: true },
      { key: 'ctd', label: 'Citrus', detail: 'Distribution' },
    ],
    onSelect: select,
  });
  const input = document.querySelector('[role=combobox]');
  const press = key => input.dispatchEvent(new KeyboardEvent('keydown', { key, bubbles: true }));
  input.value = 'absent';
  input.dispatchEvent(new Event('input'));

  expect(document.querySelector('[role=status]').textContent).toBe('No matches');
  press('Enter');
  expect(select).not.toHaveBeenCalled();
  expect(document.querySelector('dialog').open).toBe(true);
  press('ArrowDown');
  press('Enter');
  expect(select).toHaveBeenCalledWith('');
});
