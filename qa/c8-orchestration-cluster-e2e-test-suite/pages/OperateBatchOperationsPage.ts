/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {Locator, Page} from '@playwright/test';

export class OperateBatchOperationsPage {
  private page: Page;
  readonly heading: Locator;
  readonly table: Locator;
  readonly tableRows: Locator;
  readonly emptyStateMessage: Locator;
  readonly forbiddenMessage: Locator;
  readonly operationColumnHeader: Locator;
  readonly batchStateColumnHeader: Locator;
  readonly actorColumnHeader: Locator;
  readonly startDateColumnHeader: Locator;
  readonly itemsColumnHeader: Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.heading = page.getByRole('heading', {
      name: 'Batch Operations',
      level: isDesignSystem ? 1 : 2,
    });
    this.table = page.getByRole('table');
    this.tableRows = this.table.getByRole('row');
    this.emptyStateMessage = page.getByText(
      isDesignSystem ? 'No batch operations yet' : 'No batch operations found',
    );
    this.forbiddenMessage = page.getByText(/403 - You do not have permission/);
    // The DS table renders each sortable header as a button named by its label.
    this.operationColumnHeader = isDesignSystem
      ? this.table.getByRole('button', {name: /^(Sort by )?Operation$/})
      : page.getByRole('columnheader', {name: 'Sort by Operation'});
    this.batchStateColumnHeader = isDesignSystem
      ? this.table.getByRole('button', {name: /^(Sort by )?Batch state$/})
      : page.getByRole('columnheader', {name: 'Sort by Batch state'});
    this.actorColumnHeader = isDesignSystem
      ? this.table.getByRole('button', {name: /^(Sort by )?Actor$/})
      : page.getByRole('columnheader', {name: 'Sort by Actor'});
    this.startDateColumnHeader = isDesignSystem
      ? this.table.getByRole('button', {name: /^(Sort by )?Start date$/})
      : page.getByRole('columnheader', {name: 'Sort by Start date'});
    // Items is not sortable, so it has no button.
    this.itemsColumnHeader = isDesignSystem
      ? this.table.getByText('Items', {exact: true})
      : page.getByRole('columnheader', {name: 'Items'});
  }

  async goto(options?: {searchParams?: Record<string, string>}): Promise<void> {
    const base = `${process.env.CORE_APPLICATION_URL}/operate/batch-operations`;
    if (options?.searchParams) {
      const params = new URLSearchParams(options.searchParams);
      await this.page.goto(`${base}?${params.toString()}`);
    } else {
      await this.page.goto(base);
    }
  }

  getRowLinkByKey(batchOperationKey: string): Locator {
    return this.page.locator(`a[href$="/${batchOperationKey}"]`);
  }

  async clickFirstRowLink(): Promise<void> {
    await this.table.getByRole('link').first().click();
  }
}
