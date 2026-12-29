/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

type FilterCriteria = {
  processName: string;
  status: 'All' | 'Open' | 'Completed';
};

class TasklistCustomFiltersPage {
  private page: Page;
  readonly newFilterButton: Locator;
  readonly expandPanelButton: Locator;
  readonly filtersPanel: Locator;
  readonly filtersDialog: Locator;
  readonly processSelect: Locator;
  readonly statusGroup: Locator;
  readonly applyButton: Locator;
  readonly saveButton: Locator;
  readonly filterNameDialog: Locator;
  readonly filterNameInput: Locator;
  readonly saveAndApplyButton: Locator;
  readonly deleteFilterDialog: Locator;
  readonly confirmDeletionButton: Locator;

  constructor(page: Page) {
    this.page = page;
    this.newFilterButton = page.getByRole('button', {name: 'Filter tasks'});
    this.expandPanelButton = page.getByRole('button', {
      name: 'Expand to show filters',
    });
    this.filtersPanel = page.getByRole('navigation', {name: 'Filters'});
    this.filtersDialog = page.getByRole('dialog', {
      name: 'Custom filters modal',
    });
    this.processSelect = this.filtersDialog.getByRole('combobox', {
      name: 'Tasks for latest process version',
    });
    this.statusGroup = this.filtersDialog.getByRole('group', {name: 'Status'});
    this.applyButton = this.filtersDialog.getByRole('button', {
      name: 'Apply',
      exact: true,
    });
    this.saveButton = this.filtersDialog.getByRole('button', {
      name: 'Save',
      exact: true,
    });
    this.filterNameDialog = page.getByRole('dialog', {name: 'Save filter'});
    this.filterNameInput = this.filterNameDialog.getByRole('textbox', {
      name: 'Filter Name',
    });
    this.saveAndApplyButton = this.filterNameDialog.getByRole('button', {
      name: 'Save and apply',
    });
    this.deleteFilterDialog = page.getByRole('dialog', {name: 'Delete filter'});
    this.confirmDeletionButton = this.deleteFilterDialog.getByRole('button', {
      name: 'Confirm deletion',
    });
  }

  savedFilter(filterName: string): Locator {
    return this.filtersPanel.getByRole('link', {name: filterName, exact: true});
  }

  async expandFiltersPanel(): Promise<void> {
    await this.expandPanelButton.click();
    await expect(this.filtersPanel).toBeVisible();
  }

  async applyFilter(criteria: FilterCriteria): Promise<void> {
    await this.fillNewFilter(criteria);
    await this.applyButton.click();
    await expect(this.filtersDialog).toBeHidden();
    await this.assertSelectedFilter('Custom filter');
  }

  async saveFilter(
    filterName: string,
    criteria: FilterCriteria,
  ): Promise<void> {
    await this.fillNewFilter(criteria);
    await this.saveButton.click();
    await this.filterNameInput.fill(filterName);
    await this.saveAndApplyButton.click();
    await expect(this.filterNameDialog).toBeHidden();
    await this.assertSelectedFilter(filterName);
  }

  async selectSavedFilter(filterName: string): Promise<void> {
    await this.expandFiltersPanel();
    await this.savedFilter(filterName).click();
    await this.assertSelectedFilter(filterName);
  }

  async deleteFilter(filterName: string): Promise<void> {
    await this.filtersPanel
      .getByRole('listitem')
      .filter({
        has: this.page.getByRole('link', {name: filterName, exact: true}),
      })
      .getByRole('button', {name: 'Custom filter actions'})
      .click();
    await this.page.getByRole('menuitem', {name: 'Delete'}).click();
    await expect(this.deleteFilterDialog).toContainText(filterName);
    await this.confirmDeletionButton.click();
    await expect(this.deleteFilterDialog).toBeHidden();
  }

  async assertSelectedFilter(filterName: string): Promise<void> {
    await expect(
      this.page.getByRole('heading', {name: filterName, exact: true}),
    ).toBeVisible();
  }

  private async fillNewFilter({
    processName,
    status,
  }: FilterCriteria): Promise<void> {
    await this.newFilterButton.click();
    await this.processSelect.selectOption({label: `${processName} - v1`});
    await this.statusGroup.getByText(status, {exact: true}).click();
    await expect(
      this.statusGroup.getByRole('radio', {name: status, exact: true}),
    ).toBeChecked();
  }
}

export {TasklistCustomFiltersPage};
