/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';
import {OperateDiagramPage} from './OperateDiagramPage';
import {sleep} from '../utils/sleep';
import {checkUpdateOnVersion} from 'utils/zeebeClient';
import {waitForAssertion} from '../utils/waitForAssertion';

const ROW_ACTION_TIMEOUT = 15_000;
const TABLE_SETTLE_TIMEOUT = 15_000;

const getProcessInstancesTable = (
  page: Page,
  isDesignSystem = true,
): Locator =>
  isDesignSystem
    ? page.getByRole('table', {name: 'Process instances', exact: true})
    : page.getByRole('table').filter({
        has: page.getByRole('columnheader', {
          name: /^(Sort by )?Process Instance Key$/,
        }),
      });

const getDataList = (page: Page, isDesignSystem = true): Locator =>
  isDesignSystem
    ? getProcessInstancesTable(page).locator('tbody')
    : getProcessInstancesTable(page, false)
        .getByRole('rowgroup')
        .filter({hasNot: page.getByRole('columnheader')});

class OperateProcessesPage {
  private page: Page;
  private readonly isDesignSystem: boolean;
  readonly resultsText: Locator;
  readonly noMatchingInstancesMessage: Locator;
  readonly processNameFilter: Locator;
  readonly processInstanceLink: Locator;
  readonly startDateSortButton: Locator;
  readonly processInstanceKeySortButton: Locator;
  readonly versionSortButton: Locator;
  readonly processNameSortButton: Locator;
  readonly processInstancesTable: Locator;
  readonly parentProcessInstanceKeyCell: Locator;
  readonly processInstanceKeyCell: Locator;
  readonly migrateBatchOperationButton: Locator;
  readonly cancelBatchOperationButton: Locator;
  readonly applyCancelBatchOperationDialogButton: Locator;
  readonly continueMigrationDialogButton: Locator;
  readonly cancelProcessInstanceButton: Locator;
  readonly cancelProcessInstanceDialogButton: Locator;
  readonly diagram: InstanceType<typeof OperateDiagramPage>;
  readonly processActiveCheckbox: Locator;
  readonly processCompletedCheckbox: Locator;
  readonly processCanceledCheckbox: Locator;
  readonly processRunningInstancesCheckbox: Locator;
  readonly processIncidentsCheckbox: Locator;
  readonly processFinishedInstancesCheckbox: Locator;
  readonly dataList: Locator;
  readonly continueButton: Locator;
  readonly processInstancesPanel: Locator;
  readonly migrateButton: Locator;
  readonly selectAllRowsCheckbox: Locator;
  readonly retryButton: Locator;
  readonly suspendButton: Locator;
  readonly resumeButton: Locator;
  readonly cancelButton: Locator;
  readonly applyButton: Locator;
  readonly resultsCount: Locator;
  readonly scheduledOperationsIcons: Locator;
  readonly viewParentInstanceLinkInList: Locator;
  readonly processInstanceLinkByKey: (processInstanceKey: string) => Locator;
  readonly parentInstanceCell: (parentInstanceKey: string) => Locator;
  readonly versionCells: (version: string) => Locator;
  readonly calledInstanceCell: (
    rowIndex?: number,
    cellIndex?: number,
  ) => Locator;
  readonly deleteButton: Locator;
  readonly drainingTag: Locator;
  readonly deleteBatchOperationConfirmButton: Locator;
  readonly batchOperationStartedMessage: (
    batchOperationType:
      | 'Resolve Incident'
      | 'Retry'
      | 'Cancel Process Instance'
      | 'Delete Process Instance'
      | 'Suspend Process Instance'
      | 'Resume Process Instance',
  ) => Locator;
  readonly processCouldNotBeFoundMessage: Locator;
  readonly goToOperationDetailsButton: Locator;
  readonly diagramPanel: Locator;
  readonly suspendDefinitionButton: Locator;
  readonly resumeDefinitionButton: Locator;
  readonly definitionSuspendedTag: Locator;
  readonly suspensionDialog: Locator;
  readonly notification: (title: string) => Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.isDesignSystem = isDesignSystem;
    this.diagram = new OperateDiagramPage(page, isDesignSystem);
    this.resultsText = page.getByText(/\d+\+? results?$/);
    this.noMatchingInstancesMessage = page.getByText(
      isDesignSystem
        ? 'No instances match these filters'
        : 'There are no Instances matching this filter set',
    );
    this.processNameFilter = page.getByRole('combobox', {
      name: isDesignSystem ? 'Name' : 'name',
      exact: isDesignSystem,
    });
    this.processInstanceLink = page
      .getByRole('link', {
        name: 'view instance',
      })
      .first();
    this.startDateSortButton = page.getByRole('button', {
      name: isDesignSystem ? 'Sort by Start date' : 'sort by start date',
      exact: isDesignSystem,
    });
    this.processInstanceKeySortButton = page.getByRole('button', {
      name: isDesignSystem
        ? 'Sort by Process instance key'
        : 'sort by process instance key',
      exact: isDesignSystem,
    });
    this.versionSortButton = page.getByRole('button', {
      name: isDesignSystem ? 'Sort by Version' : 'sort by version',
      exact: isDesignSystem,
    });
    this.processNameSortButton = page.getByRole('button', {
      name: isDesignSystem ? 'Sort by Name' : 'sort by name',
      exact: isDesignSystem,
    });
    this.processInstancesTable = getDataList(page, isDesignSystem).getByRole(
      'row',
    );
    this.processInstanceKeyCell = getDataList(page, isDesignSystem)
      .getByRole('link', {name: /^View instance \d+$/})
      .first();
    this.parentProcessInstanceKeyCell = getDataList(page, isDesignSystem)
      .getByRole('row')
      .first()
      .getByRole('link', {name: /^View parent instance \d+$/});
    this.migrateBatchOperationButton = page.getByRole('button', {
      name: 'Migrate',
    });
    this.cancelBatchOperationButton = (
      isDesignSystem
        ? page.getByRole('toolbar', {name: 'Bulk actions'})
        : page.getByRole('group', {name: 'data table toolbar'})
    ).getByRole('button', {name: 'Cancel', exact: true});
    this.applyCancelBatchOperationDialogButton = page
      .getByRole(isDesignSystem ? 'alertdialog' : 'dialog')
      .getByRole('button', {name: 'Apply'});
    this.continueMigrationDialogButton = page
      .getByRole('dialog')
      .getByRole('button', {name: 'Continue'});
    this.cancelProcessInstanceButton = page
      .getByRole('button', {
        name: isDesignSystem ? /^Cancel instance \d+$/i : 'Cancel Instance',
      })
      .first();
    this.cancelProcessInstanceDialogButton = page
      .getByRole(isDesignSystem ? 'alertdialog' : 'dialog')
      .getByRole('button', {name: 'Apply'});
    this.processActiveCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Active', exact: true})
      : page.locator('label').filter({hasText: 'Active'});
    this.processCompletedCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Completed', exact: true})
      : page.locator('label').filter({hasText: 'Completed'});
    this.processCanceledCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Canceled', exact: true})
      : page.locator('label').filter({hasText: 'Canceled'});
    this.processRunningInstancesCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Running instances', exact: true})
      : page.locator('label').filter({hasText: 'Running Instances'});
    this.processIncidentsCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Incidents', exact: true})
      : page.locator('label').filter({hasText: 'Incidents'});
    this.processFinishedInstancesCheckbox = isDesignSystem
      ? page.getByRole('checkbox', {name: 'Finished instances', exact: true})
      : page.locator('label').filter({hasText: 'Finished Instances'});
    this.dataList = getDataList(page, isDesignSystem);
    this.continueButton = page.getByRole('button', {
      name: isDesignSystem ? 'Continue' : 'continue',
    });
    this.processInstancesPanel = page.getByRole('region', {
      name: isDesignSystem
        ? 'Process instances panel'
        : 'process instances panel',
    });
    this.migrateButton = this.processInstancesPanel.getByRole('button', {
      name: /^migrate$/i,
    });
    this.selectAllRowsCheckbox = isDesignSystem
      ? getProcessInstancesTable(page).getByRole('checkbox', {
          name: 'Select all instances',
        })
      : getProcessInstancesTable(page, false)
          .getByRole('columnheader')
          .filter({has: page.getByRole('checkbox')});
    this.retryButton = page.getByRole('button', {name: 'Retry', exact: true});
    // Exact: row actions are named "Suspend instance <key>", which a substring
    // match would hit instead of the toolbar.
    this.suspendButton = page.getByRole('button', {
      name: 'Suspend',
      exact: true,
    });
    this.resumeButton = page.getByRole('button', {name: 'Resume', exact: true});
    this.cancelButton = page.getByRole('button', {name: 'Cancel', exact: true});
    this.applyButton = page.getByRole('button', {name: 'Apply'});
    this.resultsCount = page.getByText(/\d+\+? results?/);
    this.scheduledOperationsIcons = page.getByTitle(
      /has scheduled operations/i,
    );
    this.processInstanceLinkByKey = (processInstanceKey: string) =>
      page.getByRole('link', {
        name: processInstanceKey,
      });
    this.parentInstanceCell = (parentInstanceKey: string) =>
      this.dataList.getByRole('cell', {name: parentInstanceKey});
    this.versionCells = (version: string) =>
      this.dataList.getByRole('cell', {name: version, exact: true});
    this.viewParentInstanceLinkInList = this.dataList.getByRole('link', {
      name: /view parent instance/i,
    });
    this.calledInstanceCell = (rowIndex = 0, cellIndex = 2) =>
      this.dataList
        .getByRole('row')
        .nth(rowIndex)
        .getByRole('cell')
        .nth(cellIndex);
    this.deleteButton = (
      isDesignSystem
        ? page.getByRole('toolbar', {name: 'Bulk actions'})
        : page.getByRole('group', {name: 'data table toolbar'})
    ).getByRole('button', {name: 'Delete', exact: true});
    this.drainingTag = page.getByTestId('draining-tag');
    this.deleteBatchOperationConfirmButton = page
      .getByRole(isDesignSystem ? 'alertdialog' : 'dialog')
      .getByRole('button', {name: 'Delete'});
    this.batchOperationStartedMessage = (
      batchOperationType:
        | 'Resolve Incident'
        | 'Retry'
        | 'Cancel Process Instance'
        | 'Delete Process Instance'
        | 'Suspend Process Instance'
        | 'Resume Process Instance',
    ) =>
      page.getByText(
        `Batch operation \"${batchOperationType}\" has been started`,
      );
    this.processCouldNotBeFoundMessage = isDesignSystem
      ? this.page.getByText('Process could not be found')
      : this.page.getByRole('status').getByText('Process could not be found');
    this.goToOperationDetailsButton = this.page.getByText(
      'Go to operation details',
    );
    this.diagramPanel = page.getByRole('region', {name: 'Diagram Panel'});
    this.suspendDefinitionButton = this.diagramPanel.getByRole('button', {
      name: /^Suspend Process Definition "/,
    });
    this.resumeDefinitionButton = this.diagramPanel.getByRole('button', {
      name: /^Resume Process Definition "/,
    });
    this.definitionSuspendedTag = this.diagramPanel.getByText('Suspended', {
      exact: true,
    });
    this.suspensionDialog = page.getByRole('dialog', {
      name: /^(Suspend|Resume) Process Definition$/,
    });
    // A toast with an action button renders as an alert dialog, a plain one
    // as a status.
    this.notification = (title: string) =>
      page
        .getByRole('status')
        .or(page.getByRole('alertdialog'))
        .filter({hasText: title});
  }

  /**
   * Opens the processes page with definition suspension enabled. The flag is
   * read from the URL once, when the app boots, so it has to be on the first
   * page load rather than added by a later client-side navigation.
   */
  async gotoWithDefinitionSuspension(
    searchParams: Record<string, string>,
  ): Promise<void> {
    const params = new URLSearchParams({
      ...searchParams,
      enableProcessDefinitionSuspension: 'true',
    });
    await this.page.goto(`/operate/processes?${params.toString()}`);
  }

  async suspendDefinition(options: {
    includeProcessInstances: boolean;
  }): Promise<void> {
    await this.suspendDefinitionButton.click();
    await this.confirmSuspensionDialog('Suspend', options);
  }

  async resumeDefinition(options: {
    includeProcessInstances: boolean;
  }): Promise<void> {
    await this.resumeDefinitionButton.click();
    await this.confirmSuspensionDialog('Resume', options);
  }

  private async confirmSuspensionDialog(
    confirmLabel: 'Suspend' | 'Resume',
    {includeProcessInstances}: {includeProcessInstances: boolean},
  ): Promise<void> {
    await expect(this.suspensionDialog).toBeVisible();
    const checkbox = this.suspensionDialog.getByRole('checkbox');
    if (includeProcessInstances) {
      // Carbon hides the native input behind its label, so the label takes
      // the click.
      await this.suspensionDialog
        .getByText(/^Also (suspend|resume) the /)
        .click();
    }
    await expect(checkbox).toBeChecked({checked: includeProcessInstances});
    await this.suspensionDialog
      .getByRole('button', {name: confirmLabel, exact: true})
      .click();
    await expect(this.suspensionDialog).toBeHidden();
  }

  async filterByProcessName(name: string): Promise<void> {
    await this.processNameFilter.click();
    if (this.isDesignSystem) {
      await this.page
        .getByPlaceholder('Search by process name', {exact: true})
        .fill(name);
      await this.page.getByRole('option', {name, exact: true}).click();
      await expect(this.processNameFilter).toHaveText(name);
    } else {
      await this.processNameFilter.fill(name);
      await expect(
        this.page.getByTestId('expanded-panel').getByText(name).first(),
      ).toBeVisible();
      await this.page.keyboard.press('Enter');
      await expect(this.processNameFilter).toHaveValue(name);
    }
    await waitForAssertion({
      assertion: async () => {
        await this.page
          .getByRole('heading', {name})
          .waitFor({state: 'visible'});
      },
      onFailure: async () => {
        console.log('Filter not applied, retrying...');
        await this.page.reload();
      },
    });
  }

  async clickProcessInstanceLink(): Promise<void> {
    const maxRetries = 3;
    let retryCount = 0;
    while (retryCount < maxRetries) {
      try {
        await sleep(5_000);
        await this.processInstanceLink.click();
        return;
      } catch {
        retryCount++;
        console.log(`Attempt ${retryCount} failed. Retrying...`);
        await this.page.reload();
      }
    }
    throw new Error(
      `Failed to click on process instance link after ${maxRetries} attempts.`,
    );
  }

  async checkVersion(processInstanceKey: string): Promise<void> {
    const maxRetries = 10;
    let retryCount = 0;
    while (retryCount < maxRetries) {
      try {
        await checkUpdateOnVersion('2', processInstanceKey);
        return;
      } catch {
        retryCount++;
        console.log(`Attempt ${retryCount} failed. Retrying...`);
        await this.page.reload();
      }
    }
    throw new Error(`Failed to check version after ${maxRetries} attempts.`);
  }

  async assertProcessInstanceLink(processInstanceKey: string): Promise<void> {
    await expect(
      this.page.getByRole('link', {
        name: `View instance ${processInstanceKey}`,
      }),
    ).toBeVisible();
  }

  async clickStartDateSortButton(): Promise<void> {
    await this.startDateSortButton.click();
  }

  async clickProcessInstanceKeySortButton(): Promise<void> {
    await this.processInstanceKeySortButton.click();
  }

  static async getCellInColumn(
    page: Page,
    row: Locator,
    columnHeader: string,
    isDesignSystem = true,
  ): Promise<Locator> {
    await expect(row).toBeVisible();
    if (!isDesignSystem) {
      const headers = await getProcessInstancesTable(page, false)
        .getByRole('columnheader')
        .allInnerTexts();
      const index = headers
        .map((header) => header.trim())
        .indexOf(columnHeader);
      expect(index).toBeGreaterThanOrEqual(0);
      return row.getByRole('cell').nth(index);
    }
    const escapedHeader = columnHeader.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
    const columnIndex = await row
      .locator('xpath=ancestor::table[1]')
      .getByRole('columnheader', {
        name: new RegExp(`^(Sort by )?${escapedHeader}$`, 'i'),
      })
      .evaluate((header) => (header as HTMLTableCellElement).cellIndex);
    return row.getByRole('cell').nth(columnIndex);
  }

  async getEndDateCell(): Promise<Locator> {
    return OperateProcessesPage.getCellInColumn(
      this.page,
      this.dataList.getByRole('row').first(),
      'End Date',
      this.isDesignSystem,
    );
  }

  getInstanceRow(index: number): Locator {
    return this.dataList.getByRole('row').nth(index);
  }

  getCanceledIcon(processInstanceKey: string): Locator {
    const row = OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
      this.isDesignSystem,
    );
    return this.isDesignSystem
      ? row.getByText('Canceled', {exact: true})
      : row.getByRole('img', {name: 'terminated state', exact: true});
  }

  getRetryInstanceButton(processInstanceKey: string): Locator {
    const row = OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
      this.isDesignSystem,
    );
    return this.isDesignSystem
      ? row.getByRole('button', {name: `Retry instance ${processInstanceKey}`})
      : row.getByTestId('retry-operation');
  }

  getCancelInstanceButton(processInstanceKey: string): Locator {
    const row = OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
      this.isDesignSystem,
    );
    return this.isDesignSystem
      ? row.getByRole('button', {name: `Cancel instance ${processInstanceKey}`})
      : row.getByTestId('cancel-operation');
  }

  // The per-row operation spinner is a status element rendered while an
  // operation on that instance is in progress. Scope it to the target
  // instance's row so exactly one element is matched.
  getSingleOperationSpinner(processInstanceKey: string): Locator {
    const row = OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
      this.isDesignSystem,
    );
    return this.isDesignSystem
      ? row.getByRole('status').filter({hasText: /has scheduled operations/i})
      : row.locator('.cds--inline-loading');
  }

  async clickRetryInstanceButton(processInstanceKey: string): Promise<void> {
    const button = this.getRetryInstanceButton(processInstanceKey);
    try {
      await button.click({timeout: 30000});
    } catch {
      await button.scrollIntoViewIfNeeded({timeout: 60000});
      await button.click({timeout: 60000});
    }
  }

  async clickCancelInstanceButton(processInstanceKey: string): Promise<void> {
    const button = this.getCancelInstanceButton(processInstanceKey);
    await button.scrollIntoViewIfNeeded({timeout: 30000});
    await button.click({timeout: 30000});
  }

  static getRowByProcessInstanceKey(
    page: Page,
    keyStr: string,
    isDesignSystem = true,
  ): Locator {
    return getDataList(page, isDesignSystem)
      .getByRole('row')
      .filter({
        has: page.getByRole('link', {
          name: `View instance ${keyStr}`,
          exact: true,
        }),
      });
  }
  async clickVersionSortButton(): Promise<void> {
    await this.versionSortButton.click();
  }

  async clickProcessNameSortButton(): Promise<void> {
    await this.processNameSortButton.click();
  }

  async selectProcessCheckboxByPIK(...PIK: string[]): Promise<void> {
    for (const key of PIK) {
      const checkbox = this.isDesignSystem
        ? this.page.getByRole('checkbox', {name: `Select instance ${key}`})
        : this.page.locator(`label[for$="${key}"]`);
      await checkbox.click();
    }
  }

  private batchOperationDialogButton(name: 'Apply' | 'Delete'): Locator {
    // Scope to the dialog: the toolbar carries buttons with the same accessible
    // names, so an unscoped lookup can resolve to the wrong one.
    return this.page
      .getByRole(this.isDesignSystem ? 'alertdialog' : 'dialog')
      .getByRole('button', {name, exact: true});
  }

  private async applyBatchOperationToAllInstances(options: {
    toolbarButton: Locator;
    confirmButton: Locator;
    startedMessage: Locator;
  }): Promise<void> {
    const {toolbarButton, confirmButton, startedMessage} = options;
    const selectAll = this.selectAllControl;

    await expect(async () => {
      if (!(await confirmButton.isVisible())) {
        if (!(await toolbarButton.isVisible())) {
          // Clear a stale checked header before re-selecting: the checkbox can
          // still read as checked after the selection behind it was reset, and
          // clicking it again would then deselect instead of select.
          if (await selectAll.isChecked()) {
            await selectAll.click();
          }
          await selectAll.click();
        }
        await expect(toolbarButton).toBeEnabled({timeout: 5000});
        await toolbarButton.click({timeout: 5000});
      }
      await confirmButton.click({timeout: 5000});
      await expect(startedMessage).toBeVisible({timeout: 30000});
    }).toPass({timeout: 120000});
  }

  private get selectAllControl(): Locator {
    return this.isDesignSystem
      ? this.selectAllRowsCheckbox
      : this.selectAllRowsCheckbox.locator('label');
  }

  async retryAllProcessInstancesInBatch(): Promise<void> {
    await this.applyBatchOperationToAllInstances({
      toolbarButton: this.retryButton,
      confirmButton: this.batchOperationDialogButton('Apply'),
      startedMessage: this.batchOperationStartedMessage('Resolve Incident'),
    });
  }

  async cancelAllProcessInstancesInBatch(): Promise<void> {
    await this.applyBatchOperationToAllInstances({
      // The toolbar's Cancel shares its accessible name with the dialog's own
      // Cancel, so it is scoped to the bulk actions toolbar.
      toolbarButton: this.cancelBatchOperationButton,
      confirmButton: this.batchOperationDialogButton('Apply'),
      startedMessage: this.batchOperationStartedMessage(
        'Cancel Process Instance',
      ),
    });
  }

  async suspendAllProcessInstancesInBatch(): Promise<void> {
    await this.applyBatchOperationToAllInstances({
      toolbarButton: this.suspendButton,
      confirmButton: this.batchOperationDialogButton('Apply'),
      startedMessage: this.batchOperationStartedMessage(
        'Suspend Process Instance',
      ),
    });
  }

  async resumeAllProcessInstancesInBatch(): Promise<void> {
    await this.applyBatchOperationToAllInstances({
      toolbarButton: this.resumeButton,
      confirmButton: this.batchOperationDialogButton('Apply'),
      startedMessage: this.batchOperationStartedMessage(
        'Resume Process Instance',
      ),
    });
  }

  rowByProcessInstanceKey(processInstanceKey: string): Locator {
    return OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
      this.isDesignSystem,
    );
  }

  async waitForResultCountAfterModification(count: number): Promise<void> {
    if (this.isDesignSystem) {
      return;
    }
    await expect(this.resultsCount).toHaveText(
      new RegExp(`\\b${count} results?$`),
      {timeout: 30000},
    );
  }

  async cellInColumn(row: Locator, columnHeader: string): Promise<Locator> {
    return OperateProcessesPage.getCellInColumn(
      this.page,
      row,
      columnHeader,
      this.isDesignSystem,
    );
  }

  processInstanceStateIndicator(
    processInstanceKey: string,
    state: 'incident' | 'active',
  ): Locator {
    const row = this.processInstanceRow(processInstanceKey);
    if (!this.isDesignSystem) {
      return row.getByRole('img', {name: `${state} state`, exact: true});
    }
    return row.getByText(state === 'incident' ? 'Incidents' : 'Active', {
      exact: true,
    });
  }

  async expectNoProcessSelectedMessage(): Promise<void> {
    if (!this.isDesignSystem) {
      await expect(
        this.page.getByText('There is no Process selected'),
      ).toBeVisible();
      await expect(
        this.page.getByText(
          'To see a Diagram, select a Process in the filters panel',
        ),
      ).toBeVisible();
      return;
    }
    await expect(
      this.page.getByRole('heading', {name: 'Select a process', exact: true}),
    ).toBeVisible();
    await expect(
      this.page.getByText(
        'To see a diagram, select a process in the filters panel',
      ),
    ).toBeVisible();
  }

  processInstanceRow(processInstanceKey: string): Locator {
    return getDataList(this.page, this.isDesignSystem)
      .getByRole('row')
      .filter({hasText: processInstanceKey});
  }

  /**
   * The count settles before the rows do, and Select all takes the rows — so a
   * batch started on a settled count alone can still run against the list the
   * filter replaced.
   */
  async expectInstancesTableToHoldExactly(
    processInstanceKeys: string[],
  ): Promise<void> {
    await expect(this.resultsCount).toHaveText(
      new RegExp(`\\b${processInstanceKeys.length} results?$`),
      {timeout: TABLE_SETTLE_TIMEOUT},
    );
    await expect(
      getDataList(this.page, this.isDesignSystem).getByRole('row'),
    ).toHaveCount(processInstanceKeys.length, {timeout: TABLE_SETTLE_TIMEOUT});
    for (const processInstanceKey of processInstanceKeys) {
      await expect(this.processInstanceRow(processInstanceKey)).toBeVisible({
        timeout: TABLE_SETTLE_TIMEOUT,
      });
    }
  }

  async clickSuspendRowAction(processInstanceKey: string): Promise<void> {
    await this.clickRowAction(processInstanceKey, 'Suspend');
  }

  async clickResumeRowAction(processInstanceKey: string): Promise<void> {
    await this.clickRowAction(processInstanceKey, 'Resume');
  }

  private async clickRowAction(
    processInstanceKey: string,
    operation: 'Suspend' | 'Resume',
  ): Promise<void> {
    const row = this.processInstanceRow(processInstanceKey);
    const action = this.isDesignSystem
      ? row.getByRole('button', {
          name: `${operation} instance ${processInstanceKey}`,
        })
      : row.getByTestId(`${operation.toLowerCase()}-operation`);
    await waitForAssertion({
      assertion: async () => {
        await expect(action).toBeVisible({timeout: ROW_ACTION_TIMEOUT});
      },
      onFailure: async () => {
        await this.page.reload();
      },
    });
    await action.click();
  }

  async deleteSelectedInstancesInBatch(): Promise<void> {
    await this.applyBatchOperationToAllInstances({
      toolbarButton: this.deleteButton,
      confirmButton: this.batchOperationDialogButton('Delete'),
      startedMessage: this.batchOperationStartedMessage(
        'Delete Process Instance',
      ),
    });
  }

  async clickCancelBatchOperationButton(): Promise<void> {
    // The toolbar click can be lost under load and leave the confirmation
    // dialog unopened; retry until the dialog is present, but do not re-click
    // the toolbar button once the dialog (and its backdrop) is already up.
    //
    // The batch toolbar only renders while rows are selected. A selection made
    // (by the preceding selectAllProcessInstances) while the instances query
    // is still in flight is dropped when the result lands, which unmounts the
    // toolbar even though the row checkboxes can still read as checked — so
    // waiting for the button alone never recovers. Re-select inside the retry
    // when the toolbar is gone, mirroring applyBatchOperationToAllInstances.
    const selectAll = this.selectAllControl;
    await expect(async () => {
      if (!(await this.cancelProcessInstanceDialogButton.isVisible())) {
        if (!(await this.cancelBatchOperationButton.isVisible())) {
          // Clear a stale checked header before re-selecting: the box can still
          // read as checked after the selection behind it was reset, and
          // clicking it again would then deselect instead of select.
          if (await selectAll.isChecked()) {
            await selectAll.click();
          }
          await selectAll.click();
        }
        await expect(this.cancelBatchOperationButton).toBeVisible({
          timeout: 5000,
        });
        await this.cancelBatchOperationButton.click({timeout: 5000});
      }
      await expect(this.cancelProcessInstanceDialogButton).toBeVisible({
        timeout: 5000,
      });
    }).toPass({timeout: 30000});
  }

  async clickApplyCancelBatchOperationDialogButton(): Promise<void> {
    await this.applyCancelBatchOperationDialogButton.click();
  }

  async selectAllProcessInstances(): Promise<void> {
    // A single header-checkbox click can be lost under load, leaving no rows
    // selected so the batch-operation toolbar (and its cancel button) never
    // appears. Retry until the toolbar is shown.
    const selectAll = this.selectAllControl;
    await expect(async () => {
      if (!(await this.cancelBatchOperationButton.isVisible())) {
        // Gate on the toolbar, not on the header checkbox: the header can still
        // read as checked after the selection behind it was reset by an
        // in-flight re-query, and clicking it again would then deselect. Clear
        // that stale state first, then select afresh.
        if (await selectAll.isChecked()) {
          await selectAll.click();
        }
        await selectAll.click();
      }
      await expect(this.cancelBatchOperationButton).toBeVisible({
        timeout: 5000,
      });
    }).toPass({timeout: 30000});
  }

  async clickMigrateBatchOperationButton(): Promise<void> {
    await this.migrateBatchOperationButton.click();
  }

  async clickContinueMigrationDialogButton(): Promise<void> {
    await this.continueMigrationDialogButton.click();
  }

  async clickCancelProcessInstanceButton(): Promise<void> {
    await this.cancelProcessInstanceButton.click();
  }

  async clickCancelProcessInstanceDialogButton(): Promise<void> {
    await expect(async () => {
      await expect(this.cancelProcessInstanceDialogButton).toBeVisible({
        timeout: 5000,
      });
      await this.cancelProcessInstanceDialogButton.click({timeout: 5000});
    }).toPass({timeout: 30000});
  }

  async tableHasInstanceKey(keyStr: string): Promise<boolean> {
    const meow = this.processInstancesTable.getByRole('link', {
      name: `View instance ${keyStr}`,
      exact: true,
    });
    if (await meow.count()) {
      return true;
    }
    return false;
  }

  async selectProcessInstances(count: number): Promise<void> {
    for (let i = 0; i < count; i++) {
      const maxRetries = 3;
      let retryCount = 0;

      while (retryCount < maxRetries) {
        try {
          const checkbox = this.dataList
            .getByRole('row')
            .nth(i)
            .getByRole('checkbox');

          await checkbox.waitFor({state: 'attached'});
          await sleep(200);
          if (!(await checkbox.isChecked())) {
            await checkbox.press('Space');
          }
          await sleep(100);
          break;
        } catch (error) {
          retryCount++;
          if (retryCount === maxRetries) {
            console.error(
              `Failed to select process instance ${i} after ${maxRetries} attempts`,
            );
            throw error;
          }
          console.log(
            `Attempt ${retryCount} to select process instance ${i} failed. Retrying...`,
          );
          await sleep(500);
        }
      }
    }
    const selectedText = this.isDesignSystem
      ? new RegExp(`^${count} instances? selected`)
      : `${count} ${count === 1 ? 'item' : 'items'} selected`;
    await expect(this.page.getByText(selectedText).first()).toBeVisible();
  }

  async clickMigrateButton(): Promise<void> {
    await this.migrateButton.click();
  }
  async clickContinueButton(): Promise<void> {
    await this.continueButton.click();
  }

  async startMigration(): Promise<void> {
    await this.clickMigrateButton();
    await this.clickContinueButton();
  }

  async clickViewParentInstanceFromList(): Promise<void> {
    await this.viewParentInstanceLinkInList.click();
  }

  async scrollUntilElementIsVisible(locator: Locator): Promise<void> {
    while (!(await locator.isVisible())) {
      await this.page.mouse.wheel(0, 600);
    }
  }

  async clickGoToOperationDetailsButton(): Promise<void> {
    await expect(this.goToOperationDetailsButton).toBeVisible({timeout: 30000});
    await this.goToOperationDetailsButton.click();
  }
}

export {OperateProcessesPage};
