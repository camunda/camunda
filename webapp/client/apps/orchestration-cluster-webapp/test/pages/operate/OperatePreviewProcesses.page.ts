/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';

class OperatePreviewProcessesPage extends BasePage {
	readonly processesUrl = '/operate/processes';

	constructor(page: Page) {
		super(page);
	}

	async goto(search = '') {
		return this.page.goto(`${this.processesUrl}${search}`);
	}

	get heading() {
		return this.page.getByRole('heading', {name: 'Processes'});
	}

	get nameFilter() {
		return this.page.getByLabel('Name');
	}

	get elementFilter() {
		return this.page.getByRole('combobox', {name: 'Element', exact: true});
	}

	get variableFilterDialog() {
		return this.page.getByRole('dialog', {name: 'Filter by variable'});
	}

	async addVariablesFilter() {
		await this.page.getByRole('button', {name: 'More filters'}).click();
		await this.page.getByRole('menuitem', {name: 'Variables'}).click();
	}

	get filtersPanel() {
		return this.page.getByRole('region', {name: 'Filter', exact: true});
	}

	get diagramPanel() {
		return this.page.getByRole('region', {name: 'Diagram panel'});
	}

	get instancesTable() {
		return this.page.getByRole('table', {name: 'Process instances', exact: true});
	}

	get instancesTableScrollContainer() {
		return this.page.locator('[data-slot="table-container"]').filter({has: this.instancesTable});
	}

	get diagram() {
		return this.diagramPanel.getByRole('region', {name: 'Diagram', exact: true});
	}

	get diagramHeader() {
		return this.diagramPanel.locator('header');
	}

	get suspendedBadge() {
		return this.diagramPanel.getByText('Suspended', {exact: true});
	}

	suspendDefinitionButton(definitionLabel: string) {
		return this.diagramPanel.getByRole('button', {name: `Suspend Process Definition "${definitionLabel}"`});
	}

	resumeDefinitionButton(definitionLabel: string) {
		return this.diagramPanel.getByRole('button', {name: `Resume Process Definition "${definitionLabel}"`});
	}

	deleteDefinitionButton(definitionLabel: string) {
		return this.diagramPanel.getByRole('button', {name: `Delete Process Definition "${definitionLabel}"`});
	}

	get suspensionDialog() {
		return this.page.getByRole('dialog', {name: 'Suspend Process Definition', exact: true});
	}

	get resumptionDialog() {
		return this.page.getByRole('dialog', {name: 'Resume Process Definition', exact: true});
	}

	get suspendInstancesCheckbox() {
		return this.suspensionDialog.getByRole('checkbox', {
			name: 'Also suspend the running process instances of this version',
		});
	}

	async includeRunningInstancesInSuspension() {
		await this.suspensionDialog.getByText('Also suspend the running process instances of this version').click();
	}

	get confirmSuspensionButton() {
		return this.suspensionDialog.getByRole('button', {name: 'Suspend', exact: true});
	}

	get confirmResumptionButton() {
		return this.resumptionDialog.getByRole('button', {name: 'Resume', exact: true});
	}

	get processCombobox() {
		return this.page.getByRole('combobox', {name: 'Name'});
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

	notification(title: string) {
		return this.page.getByText(title, {exact: true});
	}

	get operationDetailsButton() {
		return this.page.getByRole('button', {name: 'Go to operation details'});
	}

	diagramElement(elementId: string) {
		return this.page.locator(`[data-element-id="${elementId}"]`);
	}

	stateOverlay(label: string) {
		return this.page.getByRole('img', {name: label});
	}

	instanceRow(processInstanceKey: string) {
		return this.page.getByRole('row', {name: new RegExp(processInstanceKey)});
	}

	instanceSelectionCell(processInstanceKey: string) {
		return this.page.getByRole('checkbox', {name: `Select instance ${processInstanceKey}`});
	}

	instanceDeleteButton(processInstanceKey: string) {
		return this.page.getByRole('button', {name: `Delete instance ${processInstanceKey}`});
	}

	get batchRetryButton() {
		return this.page.getByRole('button', {name: 'Retry', exact: true});
	}

	get migrateButton() {
		return this.page.getByRole('button', {name: 'Migrate'});
	}

	get migrationContinueButton() {
		return this.page.getByRole('dialog').getByRole('button', {name: 'Continue'});
	}

	get migrationTargetProcessCombobox() {
		return this.page.getByRole('combobox', {name: 'Target', exact: true});
	}

	migrationTargetElement(sourceElementName: string) {
		return this.page.getByRole('combobox', {name: `Target element for ${sourceElementName}`, exact: true});
	}

	get deleteDefinitionDialog() {
		return this.page.getByRole('dialog', {name: 'Delete Process Definition', exact: true});
	}

	get deleteDefinitionConfirmation() {
		return this.deleteDefinitionDialog.getByText('Yes, I confirm I want to delete this process definition.');
	}

	get confirmDeleteDefinitionButton() {
		return this.deleteDefinitionDialog.getByRole('button', {name: 'Delete', exact: true});
	}
}

export {OperatePreviewProcessesPage};
