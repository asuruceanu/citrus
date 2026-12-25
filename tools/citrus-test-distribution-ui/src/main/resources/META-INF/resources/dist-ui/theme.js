export const STORAGE_THEME_KEY = 'citrus.dist.theme';

export function dashboardTheme() {
  try {
    return localStorage.getItem(STORAGE_THEME_KEY) === 'light' ? 'light' : 'dark';
  } catch {
    return 'dark';
  }
}
