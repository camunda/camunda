/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';

class OperatePreviewProcessesPage extends BasePage {
	readonly processesUrl = '/operate/processes';
	readonly #isDesignSystem: boolean;

	constructor(page: Page, isDesignSystem: boolean) {
		super(page);
		this.#isDesignSystem = isDesignSystem;
	}

	async goto(search = '') {
		return this.page.goto(`${this.processesUrl}${search}`);
	}

	get heading() {
		return this.page.getByRole('heading', {name: 'Processes'});
	}

	get nameFilter() {
		if (this.#isDesignSystem) {
			return this.page.getByLabel('Name');
		}
		return this.processCombobox;
	}

	get elementFilter() {
		return this.page.getByRole('combobox', {name: 'Element', exact: true});
	}

	async expectElementFilterSelected(name: string) {
		if (this.#isDesignSystem) {
			await expect(this.elementFilter).toContainText(name);
			return;
		}
		await expect(this.elementFilter).toHaveValue(name);
	}

	get variableFilterDialog() {
		return this.page.getByRole('dialog', {name: 'Filter by variable'});
	}

	async addVariablesFilter() {
		await this.page.getByRole('button', {name: 'More filters'}).click();
		await this.page.getByRole('menuitem', {name: 'Variables'}).click();
	}

	get variableNameInput() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('textbox', {name: 'Name', exact: true});
		}
		return this.page.getByRole('textbox', {name: 'Name'});
	}

	get variableValueInput() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('textbox', {name: 'Value', exact: true});
		}
		return this.page.getByRole('textbox', {name: 'Value'});
	}

	get filtersPanel() {
		return this.page.getByRole('region', {name: 'Filter', exact: true});
	}

	get diagramPanel() {
		return this.page.getByRole('region', {name: 'Diagram panel'});
	}

	get instancesTable() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('table', {name: 'Process instances', exact: true});
		}
		return this.page.getByRole('region', {name: 'Process Instances Panel'}).getByRole('table');
	}

	async selectInstance(processInstanceKey: string) {
		const checkbox = this.instancesTable.getByRole('checkbox', {name: `Select instance ${processInstanceKey}`});
		if (this.#isDesignSystem) {
			await checkbox.click();
			return;
		}
		await checkbox.check({force: true});
	}

	async toggleStateFilter(name: string) {
		const checkbox = this.page.getByRole('checkbox', {name, exact: true});
		if (this.#isDesignSystem) {
			await checkbox.click();
			return;
		}
		await checkbox.check({force: true});
	}

	get noProcessSelected() {
		if (this.#isDesignSystem) {
			return this.diagramPanel.getByRole('heading', {name: 'Select a process'});
		}
		return this.diagramPanel.getByText('There is no Process selected', {exact: true});
	}

	diagramProcessName(name: string) {
		if (this.#isDesignSystem) {
			return this.diagramPanel.getByText(name);
		}
		return this.diagramPanel.getByRole('heading', {name, exact: true});
	}

	get processIdLabel() {
		if (this.#isDesignSystem) {
			return this.diagramPanel.getByRole('button', {name: /Process ID/});
		}
		return this.diagramPanel.getByText('Process ID', {exact: true});
	}

	get batchModeTitle() {
		if (this.#isDesignSystem) {
			return this.page.getByText('Batch modification mode', {exact: true});
		}
		return this.page.getByTestId('frame-container').getByText('Batch Modification Mode', {exact: true});
	}

	get batchMoveScheduledText() {
		if (this.#isDesignSystem) {
			return 'Move 1 instance from “Review invoice” to “end_event”. Review the modification to confirm it.';
		}
		return 'Modification scheduled: Move 1 instance from “Review invoice” to “end_event”. Press “Review Modification” button to confirm.';
	}

	get batchMoveConfirmationText() {
		if (this.#isDesignSystem) {
			return 'Review the modification to confirm it';
		}
		return 'Press “Review Modification” button to confirm.';
	}

	async expectOneInstanceSelected() {
		if (this.#isDesignSystem) {
			await expect(this.page.getByText('1 instance selected')).toBeVisible();
			return;
		}
		await expect(this.page.getByRole('group', {name: 'data table toolbar'})).toContainText('1 item selected');
	}

	get exitConfirmation() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('alertdialog');
		}
		return this.page.getByRole('dialog', {name: 'Exit batch modification mode'});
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
