/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {BasePage} from './BasePage';

class LoginPage extends BasePage {
	async goto(redirect?: string) {
		const search = redirect === undefined ? '' : `?${new URLSearchParams({redirect})}`;
		return this.page.goto(`/operate/login${search}`);
	}

	get operateTitle() {
		return this.page.getByRole('heading', {name: 'Operate'});
	}

	get showPasswordButton() {
		return this.page.getByRole('button', {name: /show password/i});
	}

	get submitButton() {
		return this.page.getByRole('button', {name: /login/i});
	}

	get usernameInput() {
		return this.page.getByLabel(/username/i);
	}

	get passwordInput() {
		// Scoped to the textbox role: the design system's password field now ships
		// a show/hide toggle button whose aria-label also matches /password/i.
		return this.page.getByRole('textbox', {name: /password/i});
	}

	get errorMessage() {
		return this.page.getByRole('alert').filter({hasText: /.+/});
	}

	get loadingButton() {
		return this.page.getByRole('button', {name: /logging in/i});
	}

	async fillCredentials(username: string, password: string) {
		await this.usernameInput.fill(username);
		await this.passwordInput.fill(password);
	}

	async simulateAutofill(username: string, password: string) {
		for (const [field, value] of [
			[this.usernameInput, username],
			[this.passwordInput, password],
		] as const) {
			await field.evaluate((element, filledValue) => {
				if (!(element instanceof HTMLInputElement)) {
					throw new Error('Expected a login input');
				}
				element.setRangeText(filledValue, 0, element.value.length);
				element.dispatchEvent(new Event('input', {bubbles: true}));
			}, value);
		}
	}
}

export {LoginPage};
