/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {type Page} from '@playwright/test';
import {BasePage, View} from '#/pages/BasePage';
import {mockAdminClientConfig} from './mockAdminClientConfig';

class AddMappingRuleModal extends View {
	get dialog() {
		return this.page.getByRole('dialog', {name: 'Create new mapping rule'});
	}

	get mappingRuleIdInput() {
		return this.dialog.getByRole('textbox', {name: 'Mapping rule ID'});
	}

	get nameInput() {
		return this.dialog.getByRole('textbox', {name: 'Mapping rule name', exact: true});
	}

	get claimNameInput() {
		return this.dialog.getByRole('textbox', {name: 'Claim name'});
	}

	get claimValueInput() {
		return this.dialog.getByRole('textbox', {name: 'Claim value'});
	}

	get nameLabel() {
		return this.dialog.getByText('Mapping rule name', {exact: true});
	}

	get claimNameLabel() {
		return this.dialog.getByText('Claim name', {exact: true});
	}

	get claimValueLabel() {
		return this.dialog.getByText('Claim value', {exact: true});
	}

	get saveButton() {
		return this.dialog.getByRole('button', {name: 'Create mapping rule'});
	}

	get cancelButton() {
		return this.dialog.getByRole('button', {name: 'Cancel'}).filter({hasText: 'Cancel'});
	}

	get closeButton() {
		return this.dialog.getByRole('button', {name: 'Cancel'}).filter({hasNotText: 'Cancel'});
	}
}

class EditMappingRuleModal extends View {
	get dialog() {
		return this.page.getByRole('dialog', {name: 'Edit mapping rule'});
	}

	get nameInput() {
		return this.dialog.getByRole('textbox', {name: 'Mapping rule name', exact: true});
	}

	get claimNameInput() {
		return this.dialog.getByRole('textbox', {name: 'Claim name'});
	}

	get claimValueInput() {
		return this.dialog.getByRole('textbox', {name: 'Claim value'});
	}

	get saveButton() {
		return this.dialog.getByRole('button', {name: 'Update mapping rule'});
	}
}

class DeleteMappingRuleModal extends View {
	get dialog() {
		return this.page.getByRole('alertdialog', {name: 'Delete mapping rule'});
	}

	get confirmButton() {
		return this.dialog.getByRole('button', {name: 'Delete mapping rule'});
	}
}

class AdminMappingRulesPage extends BasePage {
	readonly addModal: AddMappingRuleModal;
	readonly editModal: EditMappingRuleModal;
	readonly deleteModal: DeleteMappingRuleModal;

	constructor(page: Page) {
		super(page);
		this.addModal = new AddMappingRuleModal(page);
		this.editModal = new EditMappingRuleModal(page);
		this.deleteModal = new DeleteMappingRuleModal(page);
	}

	async mockClientConfig(script?: string) {
		await mockAdminClientConfig(this.page, script);
	}

	async goto() {
		return this.page.goto('/admin/mapping-rules');
	}

	get addButton() {
		return this.page.getByRole('button', {name: 'Create mapping rule'});
	}

	get searchInput() {
		return this.page.getByRole('searchbox');
	}

	row(name: string) {
		return this.page.getByRole('row', {name: new RegExp(name)});
	}

	rowActionsButton(name: string) {
		return this.row(name).getByRole('button', {name: /row actions/i});
	}

	menuItem(name: 'Edit' | 'Delete') {
		return this.page.getByRole('menuitem', {name, exact: true});
	}
}

export {AdminMappingRulesPage};
