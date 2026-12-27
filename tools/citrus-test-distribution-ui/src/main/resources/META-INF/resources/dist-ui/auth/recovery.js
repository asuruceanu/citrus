import { page, copy } from './page.js';
export function mount(root) {
  const find = page(root, 'recovery');
  find('#instance').textContent = location.origin;
  copy(
    find('#copy'),
    () =>
      Array.from(
        find('#checklist').children,
        (row) => row.querySelector('dt').textContent + ': ' + row.querySelector('dd').textContent,
      ).join('\n'),
    find('.copy-feedback'),
    'Checklist copied',
  );
}
