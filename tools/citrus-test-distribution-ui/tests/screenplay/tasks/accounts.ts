import { Masked, Task, Wait } from '@serenity-js/core';
import { equals } from '@serenity-js/assertions';
import { By, PageElement, isVisible, Navigate, Enter, Click } from '@serenity-js/web';
import { field,button } from '../ui/account';
import { screenTitle, feedback } from '../questions/screen';

type Login = {email:string,password:string};
export const open = (url:string,page='overview') => Navigate.to(url+'/ui/index.html#'+page);
export const setup = (url:string,admin:Login) => Task.where('#actor creates the first administrator',
  open(url),Wait.until(screenTitle(),equals('Welcome to Citrus Test Distribution')),
  Enter.theValue(admin.email).into(field('email')),Enter.theValue(Masked.valueOf(admin.password)).into(field('password')),
  Enter.theValue(Masked.valueOf(admin.password)).into(field('confirmPassword')),Click.on(button('Create administrator')),
  Wait.until(screenTitle(),equals('Administrator created')));
export const signIn = (url:string,user:Login) => Task.where('#actor signs in locally',open(url,'login'),
  Wait.until(screenTitle(),equals('Sign in to your dashboard')),Enter.theValue(user.email).into(field('username')),
  Enter.theValue(Masked.valueOf(user.password)).into(field('password')),Click.on(button('Sign in')),
  Wait.until(PageElement.located(By.css('.sidebar')), isVisible()));
export const signOut = (url:string) => Task.where('#actor signs out',open(url,'logout'),
  Wait.until(screenTitle(),equals('Sign out')),Click.on(button('Sign out')),Wait.until(screenTitle(),equals('Sign in to your dashboard')));
export const configureGitHub = (url:string) => Task.where('#actor enables the GitHub provider',
  open(url,'providers'), Wait.until(screenTitle(),equals('Authentication Providers')),
  Click.on(button('Configure')), Click.on(field('enabled')), Enter.theValue('browser-client').into(field('clientId')),
  Enter.theValue(Masked.valueOf('browser-secret')).into(field('clientSecret')),
  Click.on(button('Save GitHub settings')), Wait.until(feedback(),equals('Provider settings saved')));
