/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

class TasklistCustomFiltersPage {
  private page: Page;
  readonly filterSelectButton: Locator;
  readonly newFilterMenuItem: Locator;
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
    this.filterSelectButton = page.getByRole('button', {
      name: /^Filters(:|$)/,
    });
    this.newFilterMenuItem = this.menuItem('New filter');
    this.filtersDialog = page.getByRole('dialog', {name: 'Apply filters'});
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
    this.deleteFilterDialog = page.getByRole('alertdialog', {
      name: 'Delete filter',
    });
    this.confirmDeletionButton = this.deleteFilterDialog.getByRole('button', {
      name: 'Confirm deletion',
    });
  }

  menuItem(name: string): Locator {
    return this.page.getByRole('menuitem', {name, exact: true});
  }

  async openFilterMenu(): Promise<void> {
    await this.filterSelectButton.click();
    await expect(this.newFilterMenuItem).toBeVisible();
  }

  async closeFilterMenu(): Promise<void> {
    await this.page.keyboard.press('Escape');
    await expect(this.newFilterMenuItem).toBeHidden();
  }

  async applyFilter(criteria: {
    processName: string;
    status: 'All' | 'Open' | 'Completed';
  }): Promise<void> {
    await this.fillNewFilter(criteria);
    await this.applyButton.click();
    await expect(this.filtersDialog).toBeHidden();
    await this.assertSelectedFilter('Custom');
  }

  async saveFilter(
    filterName: string,
    criteria: {processName: string; status: 'All' | 'Open' | 'Completed'},
  ): Promise<void> {
    await this.fillNewFilter(criteria);
    await this.saveButton.click();
    await this.filterNameInput.fill(filterName);
    await this.saveAndApplyButton.click();
    await expect(this.filterNameDialog).toBeHidden();
    await this.assertSelectedFilter(filterName);
  }

  async selectSavedFilter(filterName: string): Promise<void> {
    await this.openFilterMenu();
    await this.menuItem(filterName).click();
    await this.assertSelectedFilter(filterName);
  }

  async deleteFilter(filterName: string): Promise<void> {
    await this.openFilterMenu();
    await this.menuItem(`Custom filter actions - ${filterName}`).click();
    await this.menuItem('Delete').click();
    await expect(this.deleteFilterDialog).toContainText(filterName);
    await this.confirmDeletionButton.click();
    await expect(this.deleteFilterDialog).toBeHidden();
  }

  async assertSelectedFilter(filterName: string): Promise<void> {
    await expect(this.filterSelectButton).toHaveText(filterName);
  }

  private async fillNewFilter({
    processName,
    status,
  }: {
    processName: string;
    status: 'All' | 'Open' | 'Completed';
  }): Promise<void> {
    await this.openFilterMenu();
    await this.newFilterMenuItem.click();
    await this.processSelect.click();
    await this.page
      .getByRole('option', {name: `${processName} - v1`, exact: true})
      .click();
    const statusOption = this.statusGroup.getByRole('radio', {
      name: status,
      exact: true,
    });
    await statusOption.click();
    await expect(statusOption).toBeChecked();
  }
}

export {TasklistCustomFiltersPage};
