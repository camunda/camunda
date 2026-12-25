/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {type Page} from '@playwright/test';
import {BasePage} from '#/pages/BasePage';

class OperatePreviewDecisionsPage extends BasePage {
	readonly decisionsUrl = '/operate-preview/decisions';

	constructor(page: Page) {
		super(page);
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
}

export {OperatePreviewDecisionsPage};
