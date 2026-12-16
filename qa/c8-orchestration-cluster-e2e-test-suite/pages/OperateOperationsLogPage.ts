/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect, type Locator, type Page} from '@playwright/test';

export class OperateOperationsLogPage {
  private page: Page;
  private readonly isDesignSystem: boolean;
  readonly operationsLogTable: Locator;
  readonly operationsLogTableRows: Locator;
  readonly operationsLogHeading: Locator;
  readonly noResultsMessage: Locator;
  readonly processInstanceKeyFilter: Locator;
  readonly processInstanceCells: Locator;
  readonly operationTypeColumnHeader: Locator;
  readonly entityTypeColumnHeader: Locator;
  readonly entityKeyColumnHeader: Locator;
  readonly actorColumnHeader: Locator;
  readonly dateColumnHeader: Locator;
  readonly resetFiltersButton: Locator;
  readonly versionFilter: Locator;
  readonly versionOptions: Locator;
  readonly rowsWithOperationType: (operationType: string) => Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.isDesignSystem = isDesignSystem;
    this.operationsLogTable = page.getByRole('table');
    this.operationsLogTableRows = this.operationsLogTable.getByRole('row');
    this.operationsLogHeading = page.getByRole('heading', {
      level: 2,
      name: /^operations log(\s+-\s+\d+\+? results?)?$/i,
    });
    this.noResultsMessage = page.getByText(
      isDesignSystem
        ? /no operations match these filters/i
        : /no operations log found/i,
    );
    this.processInstanceKeyFilter = page.getByLabel('Process instance key');
    this.processInstanceCells = this.operationsLogTable.getByRole('cell', {
      name: /process instance/i,
    });
    this.operationTypeColumnHeader = page.getByRole('columnheader', {
      name: 'Operation type',
    });
    this.entityTypeColumnHeader = page.getByRole('columnheader', {
      name: 'Entity type',
    });
    this.entityKeyColumnHeader = page.getByRole('columnheader', {
      name: 'Entity key',
    });
    this.actorColumnHeader = page.getByRole('columnheader', {name: 'Actor'});
    this.dateColumnHeader = page.getByRole('columnheader', {name: 'Date'});
    this.resetFiltersButton = page.getByRole('button', {
      name: /reset filters/i,
    });
    this.versionFilter = page.getByRole('combobox', {name: 'Version'});
    this.versionOptions = page.getByRole('listbox').getByRole('option');
    this.rowsWithOperationType = (operationType: string) =>
      this.operationsLogTableRows.filter({
        has: page.getByRole('cell', {name: operationType, exact: true}),
      });
  }

  async openVersionFilter(): Promise<void> {
    await expect(this.versionFilter).toBeEnabled();
    await expect(async () => {
      if (!(await this.versionOptions.first().isVisible())) {
        await this.versionFilter.click();
      }
      await expect(this.versionOptions.first()).toBeVisible({timeout: 5_000});
    }).toPass({timeout: 30_000});
  }

  async selectVersion(option: string): Promise<void> {
    await this.openVersionFilter();
    await this.page.getByRole('option', {name: option, exact: true}).click();
  }

  /** The suspension flag is read once, when the app boots from this URL. */
  async gotoWithDefinitionSuspension(
    searchParams: Record<string, string>,
  ): Promise<void> {
    await this.gotoOperationsLogPage({
      searchParams: {
        ...searchParams,
        enableProcessDefinitionSuspension: 'true',
      },
    });
  }

  async gotoOperationsLogPage(options?: {
    searchParams?: Record<string, string>;
  }): Promise<void> {
    const {searchParams} = options ?? {};
    if (searchParams) {
      const params = new URLSearchParams(searchParams);
      await this.page.goto(
        `${process.env.CORE_APPLICATION_URL}/operate/operations-log?${params.toString()}`,
      );
    } else {
      await this.page.goto(
        `${process.env.CORE_APPLICATION_URL}/operate/operations-log`,
      );
    }
  }

  async getRowCount(): Promise<number> {
    return this.operationsLogTableRows.count();
  }
}
