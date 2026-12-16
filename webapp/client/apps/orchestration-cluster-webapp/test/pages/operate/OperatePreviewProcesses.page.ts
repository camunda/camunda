/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';
import {OperateMigrationDiagram} from '#/pages/operate/OperateMigrationDiagram';

class OperatePreviewProcessesPage extends BasePage {
	readonly processesUrl = '/operate-preview/processes';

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

	get migrationSourceDiagram() {
		return new OperateMigrationDiagram(this.page, this.page.getByRole('region', {name: 'Source Diagram', exact: true}));
	}

	get migrationTargetDiagram() {
		return new OperateMigrationDiagram(this.page, this.page.getByRole('region', {name: 'Target Diagram', exact: true}));
	}

	migrationMappingCell(name: string) {
		return this.page.getByRole('cell', {name, exact: true});
	}
}

export {OperatePreviewProcessesPage};
