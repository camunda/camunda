/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, type Locator, type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';
import {variableRowName} from '#/shared-test-modules/variable-row';

class OperatePreviewProcessInstancePage extends BasePage {
	readonly #isDesignSystem: boolean;

	constructor(page: Page, isDesignSystem: boolean) {
		super(page);
		this.#isDesignSystem = isDesignSystem;
	}

	async goto(processInstanceId: string, path = '') {
		return this.page.goto(`/operate/processes/${processInstanceId}${path}`);
	}

	get heading() {
		return this.page.getByRole('heading', {name: 'Operate Process Instance'});
	}

	get header() {
		return this.page.getByRole('group', {name: 'Instance header'});
	}

	headerText(text: string) {
		return this.header.getByText(text);
	}

	get actionsButton() {
		return this.header.getByRole('button', {name: 'Actions'});
	}

	get breadcrumb() {
		return this.page.getByRole('navigation', {name: 'breadcrumb'});
	}

	breadcrumbLink(name: string) {
		return this.breadcrumb.getByRole('link', {name});
	}

	get breadcrumbMoreButton() {
		return this.breadcrumb.getByRole('button', {name: 'More'});
	}

	get menu() {
		return this.page.getByRole('menu');
	}

	menuItem(name: string | RegExp) {
		return this.menu.getByRole('menuitem', {name});
	}

	get diagramPanel() {
		return this.page.getByRole('region', {name: 'Process instance diagram'});
	}

	get diagram() {
		return this.diagramPanel.getByRole('region', {name: 'Diagram', exact: true});
	}

	stateOverlay(name: string) {
		const escapedName = name.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
		if (this.#isDesignSystem) {
			return this.diagramPanel.getByRole('img', {name: new RegExp(`(^|, )${escapedName}$`)});
		}
		const overlayLabel = name.slice(name.lastIndexOf(', ') + 1).trim();
		return this.diagramPanel.getByRole('img', {name: overlayLabel, exact: true});
	}

	diagramElement(elementId: string) {
		return this.diagramPanel.locator(`[data-element-id="${elementId}"]`);
	}

	get historyPanel() {
		return this.page.getByRole('region', {name: 'Instance History'});
	}

	get historyTree() {
		return this.historyPanel.getByRole('tree', {name: 'Instance History'});
	}

	historyItem(name: string | RegExp) {
		return this.historyTree.getByRole('treeitem', {name});
	}

	historyRootRow() {
		if (this.#isDesignSystem) {
			return this.historyTree.locator('[role="treeitem"][aria-level="1"]');
		}
		return this.historyTree.getByRole('treeitem').first();
	}

	historyStateIcon(row: Locator) {
		const icons = row.locator('[data-testid$="-icon"]');
		if (this.#isDesignSystem) {
			return icons;
		}
		return icons.first();
	}

	historyRootItem(name: string) {
		if (this.#isDesignSystem) {
			return this.historyItem(name);
		}
		return this.historyTree.getByText(name, {exact: true});
	}

	get documentsFilter() {
		const role = this.#isDesignSystem ? 'radio' : 'button';
		return this.page.getByRole(role, {name: 'Documents', exact: true});
	}

	async expectDocumentsFilterSelected() {
		const attribute = this.#isDesignSystem ? 'aria-checked' : 'aria-pressed';
		await expect(this.documentsFilter).toHaveAttribute(attribute, 'true');
	}

	async toggleEndDateTimestamps() {
		if (this.#isDesignSystem) {
			await this.page.getByRole('switch', {name: 'End date'}).click();
			return;
		}
		await this.page.getByText('End date', {exact: true}).click();
	}

	searchResultItem(name: string | RegExp) {
		return this.historyPanel.getByRole('tree', {name: 'Search results'}).getByRole('treeitem', {name});
	}

	get variablesList() {
		return this.page.getByRole('table', {name: 'Variable List'});
	}

	variableRow(name: string) {
		return this.variablesList.getByRole('row', {name: variableRowName(name)});
	}

	get incidentsList() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('region', {name: 'Incidents list'});
		}
		return this.page.getByRole('region', {name: 'Instance History'});
	}

	get incidentsTable() {
		if (this.#isDesignSystem) {
			return this.incidentsList.getByRole('table');
		}
		return this.page.getByRole('table').filter({has: this.page.getByRole('columnheader', {name: 'Failing Element'})});
	}

	get expandIncidentRowButton() {
		if (this.#isDesignSystem) {
			return this.incidentsTable.getByRole('button', {name: 'Expand row'});
		}
		return this.incidentsTable.getByRole('button', {name: 'Expand current row'});
	}

	get headerOperationFailureStatus() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('status').getByText('Failed');
		}
		return this.page.getByRole('status').getByText(/Couldn.t create operation/);
	}

	get incidentsTab() {
		return this.tab('Incidents');
	}

	get listenersList() {
		return this.page.getByRole('table', {name: 'Listeners List'});
	}

	get elementInstanceDetailsList() {
		return this.page.getByRole('table', {name: 'Element Instance Details'});
	}

	get operationsLogTable() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('table', {name: 'Operations Log List'});
		}
		return this.page.getByRole('table').filter({has: this.page.getByRole('columnheader', {name: 'Operation type'})});
	}

	get operationsLogEmptyState() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('heading', {name: 'No operations yet'});
		}
		return this.page.getByText('No operations found for this instance', {exact: true});
	}

	get tabPanel() {
		if (this.#isDesignSystem) {
			return this.page.getByRole('tabpanel');
		}
		return this.page.getByRole('navigation', {name: 'Process instance tabs'}).locator('xpath=following-sibling::*[1]');
	}

	tab(name: string) {
		if (this.#isDesignSystem) {
			return this.page.getByRole('tab', {name});
		}
		return this.page.getByRole('navigation', {name: 'Process instance tabs'}).getByRole('link', {name});
	}

	async expectTabSelected(name: string) {
		if (this.#isDesignSystem) {
			await expect(this.tab(name)).toHaveAttribute('aria-selected', 'true');
			return;
		}
		await expect(this.tab(name)).toHaveAttribute('aria-current', 'page');
	}

	get variablesTab() {
		return this.tab('Variables');
	}
	action(label: string, key: string) {
		return this.page.getByRole('button', {name: `${label} instance ${key}`});
	}

	notificationDismissButton(title: string) {
		if (this.#isDesignSystem) {
			return this.page.getByRole('button', {name: 'Dismiss'});
		}
		return this.page.getByRole('status').filter({hasText: title}).getByRole('button', {name: 'close notification'});
	}

	confirmationDialog(name?: string) {
		const options = name === undefined ? undefined : {name};
		return this.page.getByRole(this.#isDesignSystem ? 'alertdialog' : 'dialog', options);
	}

	dialog(name: string) {
		return this.page.getByRole('dialog', {name, exact: true});
	}

	async revealDisabledPreviewReason(row: Locator) {
		const previewButton = row.getByRole('button', {name: 'Preview'});
		if (this.#isDesignSystem) {
			await previewButton.locator('xpath=..').focus();
			return;
		}
		await previewButton.hover({force: true});
	}

	variableByName(name: string) {
		return this.page.getByRole('row').filter({has: this.page.getByRole('cell', {name, exact: true})});
	}

	incidentRow(errorMessage: string) {
		return this.page.getByRole('row').filter({hasText: errorMessage});
	}

	waitStateStatus(text: string) {
		return this.page.getByText(text, {exact: true});
	}

	get waitingOverlays() {
		return this.page.getByText('Waiting', {exact: true});
	}

	modificationHelperDontShowAgain(helper: Locator) {
		if (this.#isDesignSystem) {
			return helper.getByRole('checkbox', {name: "Don't show this message next time"});
		}
		return helper.getByText("Don't show this message next time");
	}

	get modificationModeContinueButton() {
		return this.dialog('Process Instance Modification Mode').getByRole('button', {name: 'Continue'});
	}

	get reviewModificationsButton() {
		return this.page.getByRole('button', {name: 'Review Modifications'});
	}

	async enterModificationMode(processInstanceId: string) {
		await this.page.getByRole('button', {name: `Modify instance ${processInstanceId}`}).click();
		await this.modificationModeContinueButton.click();
	}
}

export {OperatePreviewProcessInstancePage};
