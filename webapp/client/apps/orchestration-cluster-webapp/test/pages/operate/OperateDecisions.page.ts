/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {BasePage} from '#/pages/BasePage';
import {Notifications} from '#/pages/Notifications';
import type {Page} from '@playwright/test';

class OperateDecisionsPage extends BasePage {
	readonly decisionsUrl = '/operate/decisions';
	readonly notifications: Notifications;

	constructor(page: Page) {
		super(page);
		this.notifications = new Notifications(page);
	}

	async goto(search = '') {
		return this.page.goto(`${this.decisionsUrl}${search}`);
	}

	get heading() {
		return this.page.getByRole('heading', {name: 'Decisions'});
	}

	get moreFiltersButton() {
		return this.page.getByRole('button', {name: 'More filters'});
	}

	get decisionPanel() {
		return this.page.getByRole('region', {name: 'Decision Panel'});
	}

	get decisionViewer() {
		return this.page.getByTestId('decision-viewer');
	}

	get instancesTable() {
		return this.page.getByRole('table', {name: 'Decision instances', exact: true});
	}

	get instancesTableScrollContainer() {
		return this.page.locator('[data-slot="table-container"]').filter({has: this.instancesTable});
	}

	get panelResizeHandle() {
		return this.page.locator('.__dbk__dragger');
	}

	get deleteDefinitionButton() {
		return this.page.getByRole('button', {name: /Delete decision definition/});
	}

	get deleteDefinitionDialog() {
		return this.page.getByRole('dialog', {name: 'Delete DRD', exact: true});
	}

	get confirmDeleteButton() {
		return this.page.getByRole('button', {name: 'Delete', exact: true});
	}

	get confirmation() {
		return this.page.getByText('Yes, I confirm I want to delete this DRD and all related instances.');
	}

	async deleteDefinition() {
		await this.deleteDefinitionButton.click();
		await this.confirmation.click();
		await this.confirmDeleteButton.click();
	}

	async preloadDashboard() {
		await this.page.getByRole('link', {name: 'Dashboard', exact: true}).hover();
	}

	get decisionNameCombobox() {
		return this.page.getByRole('combobox', {name: 'Name'});
	}

	get decisionVersionCombobox() {
		return this.page.getByRole('combobox', {name: 'Version'});
	}

	get decisionTableHitPolicy() {
		return this.page.getByText('Hit policy:');
	}
}

export {OperateDecisionsPage};
