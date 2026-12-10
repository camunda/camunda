/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';
import {Notifications} from '#/pages/Notifications';

class OperateDecisionsPage extends BasePage {
	readonly decisionsUrl = '/operate/decisions';
	readonly notifications: Notifications;
	readonly #isDesignSystem: boolean;

	constructor(page: Page, isDesignSystem: boolean) {
		super(page);
		this.notifications = new Notifications(page);
		this.#isDesignSystem = isDesignSystem;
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
		return this.page.getByRole('region', {name: 'Decision panel'});
	}

	get decisionPanelPlaceholder() {
		if (this.#isDesignSystem) {
			return this.decisionPanel.getByRole('heading', {name: 'Select a decision'});
		}
		return this.decisionPanel.getByText('There is no Decision selected');
	}

	get versionPlaceholder() {
		if (this.#isDesignSystem) {
			return this.page.getByText('Select a decision first to choose a version', {exact: true});
		}
		return this.page.getByText('Select a Decision Version', {exact: true});
	}

	get decisionViewer() {
		return this.page.getByTestId('decision-viewer');
	}

	get instancesTable() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('table', {name: 'Decision instances', exact: true});
		}
		return this.page
			.getByRole('table')
			.filter({has: this.page.getByRole('columnheader', {name: /Decision Instance Key/})});
	}

	get deleteConfirmationDialog() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('alertdialog');
		}
		return this.page.getByRole('dialog');
	}

	get evaluationDateRangeField() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('group', {name: 'Evaluation date range'});
		}
		return this.page.getByRole('textbox', {name: 'Evaluation Date Range'});
	}

	get evaluationDateRangeTrigger() {
		if (this.#isDesignSystem) {
			return this.evaluationDateRangeField.getByRole('button', {name: /^Evaluation date range/});
		}
		return this.page.getByRole('button', {name: 'Open date range modal'});
	}

	get evaluationDatePicker() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('grid').first();
		}
		return this.page.getByRole('dialog', {name: 'Filter decisions by evaluation date'});
	}

	async selectRow(name: string) {
		const checkbox = this.page.getByRole('checkbox', {name});
		if (this.#isDesignSystem) {
			await checkbox.click();
			return;
		}
		await checkbox.check({force: true});
	}

	get bulkActionBarSelector() {
		if (this.#isDesignSystem) {
			return '[data-slot="data-table-batch-actions"]';
		}
		return '.cds--batch-actions';
	}

	async expectOneInstanceSelected() {
		if (this.#isDesignSystem) {
			await expect(this.page.getByRole('toolbar', {name: 'Bulk actions'})).toContainText('1 instance selected');
			return;
		}
		await expect(this.page.getByRole('group', {name: 'data table toolbar'})).toContainText('1 item selected');
	}

	get instancesTableScrollContainer() {
		return this.page.locator('[data-slot="table-container"]').filter({has: this.instancesTable});
	}

	get panelResizeHandle() {
		return this.page.locator('.__dbk__dragger');
	}

	notificationDismissButton(title: string) {
		if (this.#isDesignSystem) {
			return this.page.getByRole('button', {name: 'Dismiss'});
		}
		return this.notifications.getByNotificationTitle(title).getByRole('button', {name: 'close notification'});
	}

	get deleteDefinitionButton() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('button', {name: /Delete DRD/});
		}
		return this.page.getByRole('button', {name: /Delete Decision Definition/});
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

	async expectDecisionNameFilterEmpty() {
		const nameCombobox = this.page.getByRole('combobox', {name: 'Name', exact: true});
		if (this.#isDesignSystem) {
			await expect(nameCombobox).toHaveText('Search by decision name');
			return;
		}
		await expect(nameCombobox).toHaveValue('');
	}

	get decisionVersionCombobox() {
		return this.page.getByRole('combobox', {name: 'Version'});
	}

	get decisionTableHitPolicy() {
		return this.page.getByText('Hit policy:');
	}
}

export {OperateDecisionsPage};
