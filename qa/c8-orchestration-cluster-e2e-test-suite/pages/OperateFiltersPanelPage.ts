/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

type OptionalFilter =
  | 'Variables'
  | 'Process Instance Key(s)'
  | 'Parent Process Instance Key'
  | 'Batch Operation Key'
  | 'Error Message'
  | 'Business ID'
  | 'Start Date Range'
  | 'End Date Range'
  | 'Failed job but retries left';

// The Business ID advanced string filter only renders the operators
// configured via `selectableOperators` in OptionalFiltersFormGroup.tsx
// ($eq / $like / $in) — keep this type in sync with that configuration.
export type AdvancedStringFilterOperator = 'equals' | 'contains' | 'is one of';

export class OperateFiltersPanelPage {
  private page: Page;
  readonly activeInstancesCheckbox: Locator;
  readonly suspendedInstancesCheckbox: Locator;
  readonly incidentsInstancesCheckbox: Locator;
  readonly runningInstancesCheckbox: Locator;
  readonly completedInstancesCheckbox: Locator;
  readonly canceledInstancesCheckbox: Locator;
  readonly finishedInstancesCheckbox: Locator;
  readonly processNameFilter: Locator;
  readonly processVersionFilter: Locator;
  readonly processNameClearButton: Locator;
  readonly processInstanceKeysFilter: Locator;
  readonly processInstanceKeysFilterOption: Locator;
  readonly parentProcessInstanceKeyFilter: Locator;
  readonly processInstanceKey: Locator;
  readonly flowNodeFilter: Locator;
  readonly batchOperationKeyFilter: Locator;
  readonly resetFiltersButton: Locator;
  readonly errorMessageFilter: Locator;
  readonly businessIdFilter: Locator;
  readonly businessIdFilterType: Locator;
  readonly startDateFilter: Locator;
  readonly openVariableFilterModalButton: Locator;
  readonly variableFilterDialog: Locator;
  readonly singleConditionNameInput: Locator;
  readonly singleConditionValueInput: Locator;
  readonly moreFiltersButton: Locator;
  readonly dateFilterDialog: Locator;
  readonly fromTimeInput: Locator;
  readonly toTimeInput: Locator;
  readonly fromDateInput: Locator;
  readonly toDateInput: Locator;
  readonly applyButton: Locator;
  readonly getOptionByName: (name: string, exact?: boolean) => Locator;
  readonly getConditionRowNameInput: (index: number) => Locator;
  readonly getConditionRowValueInput: (index: number) => Locator;

  constructor(page: Page) {
    this.page = page;
    this.activeInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Active'});
    this.suspendedInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Suspended'});
    this.completedInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Completed'});
    this.canceledInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Canceled'});
    this.runningInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Running Instances'});
    this.incidentsInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Incidents'});
    this.finishedInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Finished Instances'});
    this.processNameFilter = this.page.getByRole('combobox', {
      name: 'Name',
    });
    this.processVersionFilter = this.page.getByRole('combobox', {
      name: 'Version',
    });
    this.processNameClearButton = this.processNameFilter
      .locator('..')
      .getByRole('button', {
        name: 'Clear selected item',
      });
    this.processInstanceKeysFilterOption = this.page.getByRole('menuitem', {
      name: 'Process Instance Key(s)',
    });
    this.processInstanceKeysFilter = page.getByRole('textbox', {
      name: 'process instance key',
    });
    this.parentProcessInstanceKeyFilter = page.getByRole('textbox', {
      name: 'parent process instance key',
    });
    this.processInstanceKey = page.getByRole('textbox', {
      name: 'process instance key',
    });
    this.flowNodeFilter = this.page.getByRole('combobox', {
      name: 'element',
    });
    this.batchOperationKeyFilter = this.page.getByRole('textbox', {
      name: 'batch operation key',
    });
    this.resetFiltersButton = this.page.getByRole('button', {
      name: 'reset filters',
    });
    this.errorMessageFilter = this.page.getByRole('textbox', {
      name: 'error message',
    });
    this.businessIdFilter = this.page.getByRole('textbox', {
      name: 'Business ID',
      exact: true,
    });
    this.businessIdFilterType = this.page.getByRole('combobox', {
      name: 'Business ID filter type',
    });
    this.startDateFilter = this.page.getByRole('textbox', {
      name: 'start date range',
    });
    const filterRegion = page.getByRole('region', {
      name: 'Filter',
      exact: true,
    });
    this.openVariableFilterModalButton = filterRegion.getByRole('button', {
      name: /^(add condition|edit conditions)$/i,
    });
    this.variableFilterDialog = page.getByRole('dialog', {
      name: 'Filter by variable',
    });
    this.singleConditionNameInput = filterRegion.getByRole('textbox', {
      name: 'Name',
      exact: true,
    });
    this.singleConditionValueInput = filterRegion.getByRole('textbox', {
      name: 'Value',
      exact: true,
    });
    this.getConditionRowNameInput = (index: number) =>
      this.variableFilterDialog
        .getByRole('textbox', {name: 'Name', exact: true})
        .nth(index);
    this.getConditionRowValueInput = (index: number) =>
      this.getConditionRowNameInput(index)
        .locator("xpath=ancestor::*[.//*[@role='combobox']][1]")
        .getByRole('textbox', {name: 'Value', exact: true});
    this.moreFiltersButton = this.page.getByRole('button', {
      name: 'More Filters',
    });
    this.dateFilterDialog = this.page.getByRole('dialog');
    this.fromTimeInput = this.dateFilterDialog.getByRole('textbox', {
      name: 'From time',
      exact: true,
    });
    this.toTimeInput = this.dateFilterDialog.getByRole('textbox', {
      name: 'To time',
      exact: true,
    });
    this.fromDateInput = this.page.getByText('From date');
    this.toDateInput = this.page.getByText('To date');
    this.applyButton = this.page.getByText('Apply');
    this.getOptionByName = (name: string, exact = true) =>
      this.page.getByRole('option', {name, exact});
  }

  async validateCheckedState(
    checked: Array<Locator>,
    unChecked: Array<Locator>,
  ) {
    for (const filter of checked) {
      await expect(filter).toBeChecked();
    }

    for (const filter of unChecked) {
      await expect(filter).not.toBeChecked();
    }
  }

  async displayOptionalFilter(filterName: OptionalFilter) {
    if (await this.isOptionalFilterDisplayed(filterName)) {
      return;
    }
    await expect(this.moreFiltersButton).toBeVisible({timeout: 10000});
    const menuItem = this.page.getByRole('menuitem', {
      name: filterName,
    });
    // The item exists only while the menu is open, so retry opening it rather
    // than waiting longer. Checked before each click: clicking the trigger on
    // an open menu closes it again.
    await expect(async () => {
      if (!(await menuItem.isVisible())) {
        await this.moreFiltersButton.click();
      }
      await expect(menuItem).toBeVisible({timeout: 5000});
    }).toPass({timeout: 30000});
    await menuItem.click();
  }

  async removeOptionalFilter(filterName: OptionalFilter) {
    await this.page.getByLabel(filterName, {exact: true}).hover();
    await this.page.getByLabel(`Remove ${filterName} Filter`).click();
  }

  async isOptionalFilterDisplayed(
    filterName: OptionalFilter,
  ): Promise<boolean> {
    return await this.page.getByLabel(filterName, {exact: true}).isVisible();
  }

  async selectProcess(option: string) {
    if (await this.processNameClearButton.isVisible()) {
      await this.processNameClearButton.click();
      await expect(this.processVersionFilter).toBeDisabled({timeout: 30000});
      await expect
        .poll(() => this.page.url())
        .not.toContain('processDefinitionId');
      await expect
        .poll(() => this.page.url())
        .not.toContain('processDefinitionVersion');
    }
    await this.processNameFilter.click();
    await this.getOptionByName(option).click({timeout: 30000});
    await expect(this.processVersionFilter).toBeEnabled({timeout: 3000});
  }

  async assertProcessNameOptionVisible(option: string) {
    await this.processNameFilter.click();
    await this.processNameFilter.fill(option);
    await expect(this.getOptionByName(option)).toBeVisible({timeout: 10_000});
    await this.page.keyboard.press('Escape');
  }

  async selectVersion(option: string) {
    await expect(this.processNameFilter).toBeVisible();
    await expect(this.processVersionFilter).toBeEnabled();
    // The version dropdown can fail to open, or render before its options have
    // loaded; retry opening it until the target option is present.
    await expect(async () => {
      await this.processVersionFilter.click();
      await expect(this.getOptionByName(option)).toBeVisible({timeout: 5_000});
    }).toPass({timeout: 30_000});
    await this.getOptionByName(option).click({timeout: 30000});
  }

  /** The options of the open Version dropdown, in the order they are offered. */
  async openVersionOptions(): Promise<Locator> {
    await expect(this.processVersionFilter).toBeEnabled();
    const options = this.page.getByRole('listbox').getByRole('option');
    await expect(async () => {
      if (!(await options.first().isVisible())) {
        await this.processVersionFilter.click();
      }
      await expect(options.first()).toBeVisible({timeout: 5_000});
    }).toPass({timeout: 30_000});
    return options;
  }

  async selectFlowNode(option: string) {
    await expect(async () => {
      await this.flowNodeFilter.click();
      const optionLocator = this.getOptionByName(option, false);
      await expect(optionLocator).toBeVisible({timeout: 5_000});
      await optionLocator.click({timeout: 5_000});
    }).toPass({timeout: 30_000});
  }

  async fillBusinessIdFilter(value: string) {
    await expect(this.businessIdFilter).toBeVisible();
    await expect(this.businessIdFilter).toBeEnabled();
    await this.businessIdFilter.click();
    await this.businessIdFilter.fill('');
    await this.businessIdFilter.pressSequentially(value);
    await expect(this.businessIdFilter).toHaveValue(value, {timeout: 30000});
  }

  async selectBusinessIdFilterType(operator: AdvancedStringFilterOperator) {
    await this.businessIdFilterType.click();
    await this.page.getByRole('option', {name: operator, exact: true}).click();
  }

  async openVariableFilterModal() {
    // The modal can fail to open on the first click under load; retry the
    // click until the dialog is present, but do not click again once it is
    // already up (a second click would toggle the dialog closed).
    await expect(async () => {
      if (!(await this.variableFilterDialog.isVisible())) {
        await this.openVariableFilterModalButton.click();
      }
      await expect(this.variableFilterDialog).toBeVisible({timeout: 5_000});
    }).toPass({timeout: 30_000});
  }

  async fillSingleConditionInline(name: string, value: string) {
    await this.singleConditionNameInput.fill(name);
    await this.singleConditionValueInput.fill(value);
    await this.page.waitForTimeout(900);
  }

  async fillConditionRow(index: number, name: string, value: string) {
    await this.getConditionRowNameInput(index).fill(name);
    await this.getConditionRowValueInput(index).fill(value);
  }

  async addCondition() {
    await this.variableFilterDialog
      .getByRole('button', {name: 'Add condition'})
      .click();
  }

  async applyVariableFilter() {
    await this.variableFilterDialog
      .getByRole('button', {name: 'Apply'})
      .click();
  }

  async selectOperator(index: number, operatorLabel: string) {
    await this.variableFilterDialog
      .getByRole('combobox', {name: 'Operator', exact: true})
      .nth(index)
      .click();
    await this.page.getByRole('option', {name: operatorLabel}).click();
  }

  async openJsonEditorForRow(index: number) {
    await this.variableFilterDialog
      .getByRole('button', {name: 'Open JSON editor'})
      .nth(index)
      .click();
  }

  async cancelVariableFilterModal() {
    await this.variableFilterDialog
      .getByRole('button', {name: 'Cancel'})
      .click();
  }

  async fillProcessInstanceKeyFilter(processInstanceKey: string) {
    await expect(this.processInstanceKeysFilter).toBeVisible();
    await expect(this.processInstanceKeysFilter).toBeEnabled();
    await this.processInstanceKeysFilter.click();
    // Clear before each attempt: pressSequentially appends, so retyping over a
    // partial value would double it. The retry is for the first keystroke,
    // which the controlled input can drop before it has settled.
    await expect(async () => {
      await this.processInstanceKeysFilter.fill('');
      await this.processInstanceKeysFilter.pressSequentially(
        processInstanceKey,
      );
      await expect(this.processInstanceKeysFilter).toHaveValue(
        processInstanceKey,
        {timeout: 10000},
      );
    }).toPass({timeout: 60000});
  }

  async fillParentProcessInstanceKeyFilter(parentProcessInstanceKey: string) {
    await expect(this.parentProcessInstanceKeyFilter).toBeVisible();
    await expect(this.parentProcessInstanceKeyFilter).toBeEnabled();
    await this.parentProcessInstanceKeyFilter.fill(parentProcessInstanceKey);
    await expect(this.parentProcessInstanceKeyFilter).toHaveValue(
      parentProcessInstanceKey,
    );
  }

  async fillFromTimeInput(fromTime: string) {
    await this.fromTimeInput.clear();
    await this.fromTimeInput.fill(fromTime);
  }

  async fillToTimeInput(toTime: string) {
    await this.toTimeInput.clear();
    await this.toTimeInput.fill(toTime);
  }

  async pickDateTimeRange({
    fromDay,
    toDay,
    fromTime,
    toTime,
  }: {
    fromDay: string;
    toDay: string;
    fromTime?: string;
    toTime?: string;
  }) {
    await expect(this.dateFilterDialog).toBeVisible();

    const date = new Date();
    const monthName = date.toLocaleString('default', {month: 'long'});
    const year = date.getFullYear();

    // The modal's From/To fields share one Carbon range DatePicker. Selecting
    // the start date re-syncs the controlled value and closes the calendar, so
    // the To-date input must be reopened before the end day can be clicked —
    // mirroring how the frontend's own DateRangeField test drives this modal.
    await this.fromDateInput.click();
    await this.page.getByLabel(`${monthName} ${fromDay}, ${year}`).click();
    await this.toDateInput.click();
    await this.page.getByLabel(`${monthName} ${toDay}, ${year}`).click();

    if (fromTime !== undefined) {
      await this.fillFromTimeInput(fromTime);
    }

    if (toTime !== undefined) {
      await this.fillToTimeInput(toTime);
    }
  }

  async clickApply() {
    await this.applyButton.click();
  }

  async clickResetFilters() {
    await this.resetFiltersButton.click();
  }

  async fillErrorMessageFilter(errorMessage: string) {
    await expect(this.errorMessageFilter).toBeVisible();
    await expect(this.errorMessageFilter).toBeEnabled();
    await this.errorMessageFilter.fill(errorMessage);
    await expect(this.errorMessageFilter).toHaveValue(errorMessage);
  }

  async fillBatchOperationKeyFilter(batchOperationKey: string) {
    await expect(this.batchOperationKeyFilter).toBeVisible();
    await expect(this.batchOperationKeyFilter).toBeEnabled();
    await this.batchOperationKeyFilter.fill(batchOperationKey);
    await expect(this.batchOperationKeyFilter).toHaveValue(batchOperationKey);
  }

  async clickRunningInstancesCheckbox(): Promise<void> {
    await this.runningInstancesCheckbox.click({timeout: 60000});
  }

  async clickActiveInstancesCheckbox(): Promise<void> {
    await this.activeInstancesCheckbox.click();
  }

  /** Reads the URL rather than clicking blindly: a click on an already-checked
   * box turns the filter off. */
  async applySuspendedFilter(): Promise<void> {
    // Retried until the URL carries it: a click issued while the Processes
    // tab is still navigating is undone when that navigation lands.
    await expect(async () => {
      if (new URL(this.page.url()).searchParams.get('suspended') !== 'true') {
        await this.clickSuspendedInstancesCheckbox();
      }
      expect(new URL(this.page.url()).searchParams.get('suspended')).toBe(
        'true',
      );
    }).toPass({timeout: 30000});
  }

  async clickSuspendedInstancesCheckbox(): Promise<void> {
    await this.suspendedInstancesCheckbox.click({timeout: 60000});
  }

  async clickIncidentsInstancesCheckbox(): Promise<void> {
    await this.incidentsInstancesCheckbox.click({timeout: 60000});
  }

  async clickFinishedInstancesCheckbox(): Promise<void> {
    await this.finishedInstancesCheckbox.click({timeout: 60000});
  }

  async clickCompletedInstancesCheckbox(): Promise<void> {
    await this.completedInstancesCheckbox.click({timeout: 60000});
  }
  async clickCanceledInstancesCheckbox(): Promise<void> {
    await this.canceledInstancesCheckbox.click({timeout: 60000});
  }
}
