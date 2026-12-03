import { By, PageElement } from '@serenity-js/web';
export const field = (name:string) => PageElement.located(By.css('[name="'+name+'"]')).describedAs(name+' field');
export const button = (name:string) => PageElement.located(By.cssContainingText('button:visible',name)).describedAs(name+' button');
export const link = (name:string) => PageElement.located(By.cssContainingText('a:visible',name)).describedAs(name+' link');
export const title = PageElement.located(By.css('main h1')).describedAs('screen heading');
export const alert = PageElement.located(By.css('[role=alert]:visible, #feedback:visible, .feedback:visible')).describedAs('form feedback');

export const dialogButton = (name:string) => PageElement.located(By.cssContainingText('dialog[open] button',name));

export const credentialAction = (clientId:string, action:string) => PageElement.located(By.cssContainingText('button',action))
  .of(PageElement.located(By.cssContainingText('article.record',clientId))).describedAs(action+' for the selected credential');
