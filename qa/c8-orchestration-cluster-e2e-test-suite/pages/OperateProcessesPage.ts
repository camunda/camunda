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

const getProcessInstancesTable = (page: Page): Locator =>
  page.getByRole('table').filter({
    has: page.getByRole('columnheader', {
      name: /^(Sort by )?Process Instance Key$/,
    }),
  });

const getDataList = (page: Page): Locator =>
  getProcessInstancesTable(page)
    .getByRole('rowgroup')
    .filter({hasNot: page.getByRole('columnheader')});

class OperateProcessesPage {
  private page: Page;
  readonly processResultCount: Locator;
  readonly resultsText: Locator;
  readonly processPageHeading: Locator;
  readonly noMatchingInstancesMessage: Locator;
  readonly processNameFilter: Locator;
  readonly processInstanceLink: Locator;
  readonly startDateSortButton: Locator;
  readonly processInstanceKeySortButton: Locator;
  readonly versionSortButton: Locator;
  readonly processNameSortButton: Locator;
  readonly processInstancesTable: Locator;
  readonly parentProcessInstanceKeyCell: Locator;
  readonly versionCell: Locator;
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
  readonly expandedPanel: Locator;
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

  constructor(page: Page) {
    this.page = page;
    this.diagram = new OperateDiagramPage(page);
    this.processResultCount = page.getByTestId('result-count');
    this.resultsText = page.getByText('results');
    this.expandedPanel = page.getByTestId('expanded-panel');
    this.processPageHeading = this.expandedPanel.getByRole('heading', {
      name: 'Process',
    });
    this.noMatchingInstancesMessage = page.getByText(
      'There are no Instances matching this filter set',
    );
    this.processNameFilter = page.getByRole('combobox', {name: 'name'});
    this.processInstanceLink = page
      .getByRole('link', {
        name: 'view instance',
      })
      .first();
    this.startDateSortButton = page.getByRole('button', {
      name: 'sort by start date',
    });
    this.processInstanceKeySortButton = page.getByRole('button', {
      name: 'sort by process instance key',
    });
    this.versionSortButton = page.getByRole('button', {
      name: 'sort by version',
    });
    this.processNameSortButton = page.getByRole('button', {
      name: 'sort by name',
    });
    this.processInstancesTable = getDataList(page).getByRole('row');
    this.processInstanceKeyCell = getDataList(page)
      .getByRole('link', {name: /^View instance \d+$/})
      .first();
    this.parentProcessInstanceKeyCell = getDataList(page)
      .getByRole('row')
      .first()
      .getByRole('link', {name: /^View parent instance \d+$/});
    this.versionCell = page.getByTestId('cell-processVersion');
    this.migrateBatchOperationButton = page.getByRole('button', {
      name: 'Migrate',
    });
    this.cancelBatchOperationButton = page
      .getByRole('group', {name: 'data table toolbar'})
      .getByRole('button', {name: 'Cancel', exact: true});
    this.applyCancelBatchOperationDialogButton = page
      .getByRole('dialog')
      .getByRole('button', {name: 'Apply'});
    this.continueMigrationDialogButton = page
      .getByRole('dialog')
      .getByRole('button', {name: 'Continue'});
    this.cancelProcessInstanceButton = page
      .getByRole('button', {name: /^Cancel instance( \d+)?$/i})
      .first();
    this.cancelProcessInstanceDialogButton = page
      .getByRole('dialog')
      .getByRole('button', {name: 'Apply'});
    this.processActiveCheckbox = page
      .locator('label')
      .filter({hasText: 'Active'});
    this.processCompletedCheckbox = page
      .locator('label')
      .filter({hasText: 'Completed'});
    this.processCanceledCheckbox = page
      .locator('label')
      .filter({hasText: 'Canceled'});
    this.processRunningInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Running Instances'});
    this.processIncidentsCheckbox = page
      .locator('label')
      .filter({hasText: 'Incidents'});
    this.processFinishedInstancesCheckbox = page
      .locator('label')
      .filter({hasText: 'Finished Instances'});
    this.dataList = getDataList(page);
    this.continueButton = page.getByRole('button', {name: 'continue'});
    this.processInstancesPanel = page.getByRole('region', {
      name: 'process instances panel',
    });
    this.migrateButton = this.processInstancesPanel.getByRole('button', {
      name: /^migrate$/i,
    });
    this.selectAllRowsCheckbox = getProcessInstancesTable(page)
      .getByRole('columnheader')
      .filter({has: page.getByRole('checkbox')});
    this.retryButton = page.getByRole('button', {name: 'Retry', exact: true});
    // Exact: row actions are named "Suspend Instance <key>", which a substring
    // match would hit instead of the toolbar.
    this.suspendButton = page.getByRole('button', {
      name: 'Suspend',
      exact: true,
    });
    this.resumeButton = page.getByRole('button', {name: 'Resume', exact: true});
    this.cancelButton = page.getByRole('button', {name: 'Cancel', exact: true});
    this.applyButton = page.getByRole('button', {name: 'Apply'});
    this.resultsCount = page.getByText(/\d+ results/);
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
    this.deleteButton = page
      .getByRole('group', {name: 'data table toolbar'})
      .getByRole('button', {name: 'Delete', exact: true});
    this.drainingTag = page.getByTestId('draining-tag');
    this.deleteBatchOperationConfirmButton = page
      .getByRole('dialog')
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
    this.processCouldNotBeFoundMessage = this.page
      .getByRole('status')
      .getByText('Process could not be found');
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
    await this.processNameFilter.fill(name);
    await expect(this.expandedPanel.getByText(name).first()).toBeVisible();
    await this.page.keyboard.press('Enter');
    await expect(this.processNameFilter).toHaveValue(name);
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

  async clickProcessInstanceLink(
    processInstanceKey?: string | number,
  ): Promise<void> {
    const maxRetries = 3;
    let retryCount = 0;
    while (retryCount < maxRetries) {
      try {
        if (processInstanceKey !== undefined) {
          // The link names its instance, so this waits until the filtered
          // results contain the expected one; stale rows can never match.
          await this.page
            .getByRole('link', {name: `View instance ${processInstanceKey}`})
            .click({timeout: 30_000});
          return;
        }
        // Without a key, click only once the list has settled, so the link
        // belongs to the filtered results rather than the previous list. The
        // table exposes no loading state to wait on (its overlay is
        // aria-hidden), so require the same target on two consecutive reads.
        let previousHref: string | null | undefined;
        await expect(async () => {
          const href = await this.processInstanceLink.getAttribute('href', {
            timeout: 5_000,
          });
          const settled = href !== null && href === previousHref;
          previousHref = href;
          expect(settled, 'instance list still changing').toBe(true);
        }).toPass({intervals: [1_000], timeout: 30_000});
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

  static getProcessVersion(row: Locator): Locator {
    return row.getByTestId('cell-processVersion');
  }

  static async getCellInColumn(
    page: Page,
    row: Locator,
    columnHeader: string,
  ): Promise<Locator> {
    await expect(row).toBeVisible();
    const headers = await getProcessInstancesTable(page)
      .getByRole('columnheader')
      .allInnerTexts();
    const columnIndex = headers
      .map((header) => header.trim())
      .indexOf(columnHeader);
    expect(columnIndex).toBeGreaterThanOrEqual(0);
    return row.getByRole('cell').nth(columnIndex);
  }

  async getEndDateCell(): Promise<Locator> {
    return OperateProcessesPage.getCellInColumn(
      this.page,
      this.dataList.getByRole('row').first(),
      'End Date',
    );
  }

  getInstanceRow(index: number): Locator {
    return this.dataList.getByRole('row').nth(index);
  }

  getCanceledIcon(processInstanceKey: string): Locator {
    return OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
    ).getByRole('img', {name: 'terminated state', exact: true});
  }

  getRetryInstanceButton(processInstanceKey: string): Locator {
    return OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
    ).getByTestId('retry-operation');
  }

  getCancelInstanceButton(processInstanceKey: string): Locator {
    return OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
    ).getByTestId('cancel-operation');
  }

  // The per-row operation spinner is a Carbon InlineLoading (no data-testid)
  // rendered while an operation on that instance is in progress. Each scheduled
  // operation also leaves an `aria-live` announcer with the same
  // `.cds--inline-loading` class in the data-list, so a list-wide selector
  // matches every instance that ever had an operation and trips strict mode.
  // Scope to the target instance's row so exactly one element is matched.
  getSingleOperationSpinner(processInstanceKey: string): Locator {
    return OperateProcessesPage.getRowByProcessInstanceKey(
      this.page,
      processInstanceKey,
    ).locator('.cds--inline-loading');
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

  static getRowByProcessInstanceKey(page: Page, keyStr: string): Locator {
    return getDataList(page)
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
      await this.page.locator(`label[for$="${key}"]`).click();
    }
  }

  private batchOperationDialogButton(name: 'Apply' | 'Delete'): Locator {
    // Scope to the dialog: the toolbar carries buttons with the same accessible
    // names, so an unscoped lookup can resolve to the wrong one.
    return this.page
      .getByRole('dialog')
      .getByRole('button', {name, exact: true});
  }

  private async applyBatchOperationToAllInstances(options: {
    toolbarButton: Locator;
    confirmButton: Locator;
    startedMessage: Locator;
  }): Promise<void> {
    const {toolbarButton, confirmButton, startedMessage} = options;
    const selectAll = this.selectAllRowsCheckbox.locator('label');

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
      // Cancel, so address it by test id.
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

  processInstanceRow(processInstanceKey: string): Locator {
    return getDataList(this.page)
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
      new RegExp(`\\b${processInstanceKeys.length} results$`),
      {timeout: TABLE_SETTLE_TIMEOUT},
    );
    await expect(getDataList(this.page).getByRole('row')).toHaveCount(
      processInstanceKeys.length,
      {timeout: TABLE_SETTLE_TIMEOUT},
    );
    for (const processInstanceKey of processInstanceKeys) {
      await expect(this.processInstanceRow(processInstanceKey)).toBeVisible({
        timeout: TABLE_SETTLE_TIMEOUT,
      });
    }
  }

  async clickSuspendRowAction(processInstanceKey: string): Promise<void> {
    await this.clickRowAction(processInstanceKey, 'suspend-operation');
  }

  async clickResumeRowAction(processInstanceKey: string): Promise<void> {
    await this.clickRowAction(processInstanceKey, 'resume-operation');
  }

  private async clickRowAction(
    processInstanceKey: string,
    testId: 'suspend-operation' | 'resume-operation',
  ): Promise<void> {
    const action =
      this.processInstanceRow(processInstanceKey).getByTestId(testId);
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
    const selectAll = this.selectAllRowsCheckbox.locator('label');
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
    const selectAll = this.selectAllRowsCheckbox.locator('label');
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
          if (!(await checkbox.isChecked())) {
            await checkbox.press('Space');
          }
          await expect(checkbox).toBeChecked();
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
    const itemText = count === 1 ? 'item' : 'items';
    await expect(
      this.page.getByText(`${count} ${itemText} selected`).first(),
    ).toBeVisible();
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
