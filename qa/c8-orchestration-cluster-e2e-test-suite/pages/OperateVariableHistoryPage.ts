/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

const CHANGE_COLUMNS = {
  element: 2,
  actor: 3,
  value: 4,
  time: 5,
} as const;

type ChangeColumn = keyof typeof CHANGE_COLUMNS;

export class OperateVariableHistoryPage {
  private page: Page;
  readonly panel: Locator;
  readonly heading: Locator;
  readonly backButton: Locator;
  readonly scope: Locator;
  readonly currentValue: Locator;
  readonly count: Locator;
  readonly changesTable: Locator;
  readonly changeRows: Locator;
  readonly valueCells: Locator;
  readonly sortButton: Locator;
  readonly filterBySelectionButton: Locator;
  readonly filterChip: Locator;
  readonly removeFilterButton: Locator;
  readonly gapNotice: Locator;
  readonly emptyHeading: Locator;
  readonly emptyDescription: Locator;
  readonly changeDetails: Locator;
  readonly changeOperation: Locator;
  readonly fullDiffDialog: Locator;

  constructor(page: Page) {
    this.page = page;
    this.panel = page.getByRole('region', {name: /^History of /});
    this.heading = this.panel.getByRole('heading', {name: /^History of /});
    this.backButton = this.panel.getByRole('button', {
      name: 'Back to variables',
    });
    this.scope = this.panel.getByText(/^(Global|Local · .+)$/);
    this.currentValue = this.panel.locator(
      'dt:text-is("Current value") + dd > div > :first-child',
    );
    this.count = this.panel.getByText(/^\d+\+? changes?$/);
    this.changesTable = this.panel.getByRole('table', {name: /^Changes of /});
    this.changeRows = this.changesTable.getByRole('row').filter({
      has: page.getByRole('button', {name: /^(Expand|Collapse) change$/}),
    });
    this.valueCells = this.changeRows.locator(
      `td:nth-child(${CHANGE_COLUMNS.value})`,
    );
    this.sortButton = this.changesTable.getByRole('button', {
      name: /^Sort by time, currently/,
    });
    this.filterBySelectionButton = this.panel.getByRole('button', {
      name: /^Show only changes at /,
    });
    this.filterChip = this.panel.getByText(/^Filtered by: /);
    this.removeFilterButton = this.panel.getByRole('button', {
      name: /^Remove filter: /,
    });
    this.gapNotice = this.panel.getByText('Earlier changes not recorded', {
      exact: true,
    });
    this.emptyHeading = this.panel.getByText('No recorded changes', {
      exact: true,
    });
    this.emptyDescription = this.panel.getByText(
      "This cluster hasn't recorded any changes to this variable.",
    );
    this.changeDetails = this.changesTable.getByRole('row').filter({
      has: page.getByRole('button', {name: /^Open full (diff|value)$/}),
    });
    this.changeOperation = this.changeDetails.locator(
      'dt:text-is("Operation") + dd',
    );
    this.fullDiffDialog = page.getByRole('dialog', {name: /^Change of /});
  }

  async gotoProcessInstance(processInstanceKey: string): Promise<void> {
    await this.page.goto(
      `/operate/processes/${processInstanceKey}?enableVariableHistory=true`,
    );
  }

  viewHistoryButton(variableName: string): Locator {
    return this.page.getByRole('button', {
      name: `View history of ${variableName}`,
      exact: true,
    });
  }

  async openHistory(variableName: string): Promise<void> {
    await this.viewHistoryButton(variableName).click();
    await expect(this.heading).toHaveText(`History of ${variableName}`);
  }

  async goBack(): Promise<void> {
    await this.backButton.click();
  }

  async toggleSort(): Promise<void> {
    await this.sortButton.click();
  }

  changeRow(index: number): Locator {
    return this.changeRows.nth(index);
  }

  changeCell(index: number, column: ChangeColumn): Locator {
    return this.changeRow(index).locator(
      `td:nth-child(${CHANGE_COLUMNS[column]})`,
    );
  }

  async expandChange(index: number): Promise<void> {
    await this.changeRow(index)
      .getByRole('button', {name: 'Expand change'})
      .click();
  }

  async clickElementInChange(index: number, elementName: string) {
    await this.changeRow(index)
      .getByRole('button', {name: elementName, exact: true})
      .click();
  }

  async filterBySelection(): Promise<void> {
    await this.filterBySelectionButton.click();
  }

  async removeFilter(): Promise<void> {
    await this.removeFilterButton.click();
  }

  previousValue(container: Locator = this.changeDetails): Locator {
    return container
      .getByRole('code')
      .filter({has: this.page.getByRole('textbox', {name: 'Previous value'})})
      .locator('.view-lines');
  }

  newValue(container: Locator = this.changeDetails): Locator {
    return container.getByRole('code').last().locator('.view-lines');
  }

  async scrollNewValueToEnd(): Promise<void> {
    await this.newValue().click();
    await this.page.keyboard.press('Control+End');
  }

  async openFullDiff(): Promise<void> {
    await this.changeDetails
      .getByRole('button', {name: /^Open full (diff|value)$/})
      .click();
    await expect(this.fullDiffDialog).toBeVisible();
  }

  async gapNoticePosition(): Promise<'above' | 'below'> {
    await expect(this.gapNotice).toBeVisible();
    const notice = await this.gapNotice.boundingBox();
    const table = await this.changesTable.boundingBox();
    if (notice === null || table === null) {
      throw new Error('The gap notice or the changes table is not rendered');
    }
    if (notice.y >= table.y + table.height) {
      return 'below';
    }
    if (notice.y + notice.height <= table.y) {
      return 'above';
    }
    throw new Error('The gap notice overlaps the changes table');
  }
}
