import { Text, By, PageElement } from '@serenity-js/web';
import { title, alert } from '../ui/account';
export const screenTitle = () => Text.of(title);
export const feedback = () => Text.of(alert);

export const dialogTitle = () => Text.of(PageElement.located(By.css('dialog[open] h2')));
