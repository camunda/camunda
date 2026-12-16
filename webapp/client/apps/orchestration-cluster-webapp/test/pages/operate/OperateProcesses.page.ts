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
import {Header} from '#/pages/Header';

class OperateProcessesPage extends BasePage {
	readonly header: Header;

	constructor(page: Page) {
		super(page);
		this.header = new Header(page, 'Camunda Operate');
	}

	async goto(search = '') {
		return this.page.goto(`/operate/processes${search}`);
	}

	get filtersPanel() {
		return this.page.getByRole('region', {name: 'Filter'});
	}

	get processCombobox() {
		return this.page.getByRole('combobox', {name: 'Name'});
	}

	get elementCombobox() {
		return this.page.getByRole('combobox', {name: 'Element'});
	}

	get versionCombobox() {
		return this.page.getByRole('combobox', {name: 'Version'});
	}

	diagramElement(elementId: string) {
		return this.page.locator(`[data-element-id="${elementId}"]`);
	}

	get resetFiltersButton() {
		return this.page.getByRole('button', {name: 'Reset filters'});
	}

	get instancesTable() {
		return this.page.getByTestId('process-instances-table');
	}

	get operationStateColumn() {
		return this.instancesTable.getByRole('columnheader', {name: 'Operation State'});
	}

	operationState(state: string) {
		return this.instancesTable.getByRole('cell', {name: state, exact: true});
	}

	get variableFilterModal() {
		return this.page.getByRole('dialog', {name: 'Filter by variable'});
	}

	get variableConditionsList() {
		return this.page.getByRole('list', {name: 'Active variable filters'});
	}

	async addOptionalFilter(label: string) {
		await this.page.getByRole('button', {name: 'More Filters'}).click();
		await this.page.getByRole('menuitem', {name: label}).click();
	}

	async removeOptionalFilter(label: string) {
		await this.filtersPanel.getByRole('heading', {name: label}).hover();
		await this.page.getByRole('button', {name: `Remove ${label} Filter`}).click();
	}

	instanceLink(processInstanceKey: string) {
		return this.page.getByRole('link', {name: `View instance ${processInstanceKey}`});
	}

	get moveButton() {
		return this.page.getByRole('button', {name: 'Move'});
	}

	get migrateButton() {
		return this.page.getByRole('button', {name: 'Migrate'});
	}

	get reviewModificationButton() {
		return this.page.getByRole('button', {name: 'Review Modification'});
	}

	targetElement(id: string) {
		return this.page.locator(`[data-element-id="${id}"]`);
	}

	instanceRow(processInstanceKey: string) {
		return this.page.getByRole('row', {name: new RegExp(processInstanceKey)});
	}

	instanceSelectionCell(processInstanceKey: string) {
		return this.instanceRow(processInstanceKey).getByRole('cell', {name: `Select instance ${processInstanceKey}`});
	}

	instanceDeleteButton(processInstanceKey: string) {
		return this.instanceRow(processInstanceKey).getByRole('button', {name: /Delete/});
	}

	get batchRetryButton() {
		return this.page.getByRole('button', {name: 'Retry', exact: true});
	}

	get deleteDefinitionButton() {
		return this.page.getByRole('button', {name: /Delete Process Definition/});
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

	get diagramPanel() {
		return this.page.getByRole('region', {name: 'Diagram Panel'});
	}

	get diagramHeader() {
		return this.diagramPanel.locator('header');
	}

	suspendDefinitionButton(definitionLabel: string) {
		return this.page.getByRole('button', {name: `Suspend Process Definition "${definitionLabel}"`});
	}

	resumeDefinitionButton(definitionLabel: string) {
		return this.page.getByRole('button', {name: `Resume Process Definition "${definitionLabel}"`});
	}

	get suspendedDefinitionIndicator() {
		return this.page.getByRole('button', {
			name: 'This process definition is suspended. No new process instances can be started from it until it is resumed.',
		});
	}

	get suspensionDialog() {
		return this.page.getByRole('dialog', {name: 'Suspend Process Definition', exact: true});
	}

	get suspendInstancesCheckbox() {
		return this.suspensionDialog.getByRole('checkbox', {
			name: 'Also suspend the running process instances of this version',
		});
	}

	get confirmSuspensionButton() {
		return this.suspensionDialog.getByRole('button', {name: 'Suspend', exact: true});
	}

	async includeRunningInstancesInSuspension() {
		await this.suspensionDialog.getByText('Also suspend the running process instances of this version').click();
	}

	versionOption(name: string) {
		return this.page.getByRole('option', {name, exact: true});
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

	stateOverlay(label: string) {
		return this.page.getByRole('img', {name: label});
	}

	get migrationSourceDiagram() {
		return new OperateMigrationDiagram(
			this.page,
			this.page.getByRole('region', {name: 'Diagram', exact: true}).first(),
		);
	}

	get migrationTargetDiagram() {
		return new OperateMigrationDiagram(this.page, this.page.getByRole('region', {name: 'Diagram', exact: true}).last());
	}

	migrationMappingCell(name: string) {
		return this.page.getByRole('cell', {name, exact: true});
	}
}

export {OperateProcessesPage};
