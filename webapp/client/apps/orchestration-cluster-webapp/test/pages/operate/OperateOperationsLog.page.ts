/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {BasePage} from '#/pages/BasePage';

class OperateOperationsLogPage extends BasePage {
	async goto(search = '') {
		return this.page.goto(`/operate/operations-log${search}`);
	}

	get heading() {
		return this.page.getByRole('heading', {name: 'Operations Log', level: 1});
	}

	get table() {
		return this.page.getByRole('table', {name: 'Operations log', exact: true});
	}

	get contentPanel() {
		return this.page.getByRole('heading', {name: 'Operations Log', level: 2}).locator('xpath=ancestor::section[1]');
	}

	get filtersPanel() {
		return this.page.getByRole('region', {name: 'Filter', exact: true});
	}

	get versionCombobox() {
		return this.page.getByRole('combobox', {name: 'Version'});
	}

	get versionOptions() {
		return this.page.getByRole('listbox');
	}

	versionOption(name: string) {
		return this.versionOptions.getByRole('option', {name, exact: true});
	}

	get decisionNamesError() {
		return this.page.getByText("Couldn't load decision names. Audit logs are still available.");
	}

	get retryButton() {
		return this.page.getByRole('button', {name: 'Retry decision names'});
	}

	get actorFilter() {
		return this.page.getByRole('textbox', {name: 'Actor'});
	}

	get processFilter() {
		return this.page.getByRole('combobox', {name: 'Name'});
	}

	get versionFilter() {
		return this.page.getByRole('combobox', {name: 'Version'});
	}

	get tenantFilter() {
		return this.page.getByRole('combobox', {name: 'Select a tenant'});
	}
}

export {OperateOperationsLogPage};
