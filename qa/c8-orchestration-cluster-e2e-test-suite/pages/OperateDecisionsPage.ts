/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

type OptionalFilter =
  | 'Process Instance Key'
  | 'Decision Instance Key(s)'
  | 'Business ID'
  | 'Evaluation Date Range';

export type AdvancedStringFilterOperator = 'equals' | 'contains' | 'is one of';

interface SearchParams {
  evaluated?: string;
  failed?: string;
  [key: string]: string | undefined;
}

const escapeRegExp = (value: string) =>
  value.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');

class OperateDecisionsPage {
  private page: Page;
  private readonly isDesignSystem: boolean;
  readonly viewDecisionInstanceLink: (decisionInstanceId: string) => Locator;
  readonly decisionNameFilter: Locator;
  readonly decisionVersionFilter: Locator;
  readonly decisionViewer: Locator;
  readonly decisionInstanceKeysFilter: Locator;
  readonly filterRegion: Locator;
  readonly moreFiltersButton: Locator;
  readonly evaluatedCheckbox: Locator;
  readonly failedCheckbox: Locator;
  readonly decisionInstancesList: Locator;
  readonly businessIdFilter: Locator;
  readonly businessIdFilterType: Locator;
  readonly getOptionByName: (name: string, exact?: boolean) => Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.isDesignSystem = isDesignSystem;
    this.viewDecisionInstanceLink = (decisionInstanceId: string) =>
      isDesignSystem
        ? page.getByRole('link', {name: decisionInstanceId, exact: true})
        : page.getByRole('link', {
            name: `View decision instance ${decisionInstanceId}`,
          });

    this.decisionNameFilter = page.getByRole('combobox', {
      name: 'Name',
    });
    this.decisionVersionFilter = page.getByRole('combobox', {
      name: 'Version',
    });
    this.decisionInstanceKeysFilter = page.getByLabel(
      /^decision instance key\(s\)$/i,
    );
    this.decisionViewer = page.getByTestId('decision-viewer');
    this.filterRegion = page.getByRole('region', {name: /filter/i});
    this.moreFiltersButton = page.getByRole('button', {
      name: isDesignSystem ? /^more filters$/i : 'More Filters',
    });
    this.evaluatedCheckbox = page.getByRole('checkbox', {name: 'Evaluated'});
    this.failedCheckbox = page.getByRole('checkbox', {name: 'Failed'});
    this.decisionInstancesList = page
      .getByRole('table')
      .filter({
        has: page.getByRole('columnheader', {
          name: isDesignSystem
            ? /^(Sort by )?Decision Instance Key$/i
            : /^(Sort by )?Decision Instance Key$/,
        }),
      })
      .getByRole('rowgroup')
      .filter({hasNot: page.getByRole('columnheader')});
    this.businessIdFilter = page.getByRole('textbox', {
      name: 'Business ID',
      exact: true,
    });
    this.businessIdFilterType = page.getByRole('combobox', {
      name: 'Business ID filter type',
    });
    this.getOptionByName = (name: string, exact = true) =>
      isDesignSystem
        ? this.page.getByRole('option', {name, exact})
        : this.filterRegion.getByRole('option', {name, exact});
  }

  decisionInstanceLinksIn(scope: Locator): Locator {
    if (!this.isDesignSystem) {
      return scope.getByRole('link', {name: /View decision instance/}).first();
    }
    return scope.getByRole('link').first();
  }

  async expectDecisionNameSelected(name: string): Promise<void> {
    if (!this.isDesignSystem) {
      await expect(this.decisionNameFilter).toHaveValue(name);
      return;
    }
    await expect(this.decisionNameFilter).toHaveText(name);
  }

  async expectDecisionNameNotSelected(name: string): Promise<void> {
    if (!this.isDesignSystem) {
      await expect(this.decisionNameFilter).not.toHaveValue(name);
      return;
    }
    await expect(this.decisionNameFilter).not.toHaveText(name);
  }

  async clickViewDecisionInstanceLink(
    decisionInstanceId: string,
  ): Promise<void> {
    if (!this.isDesignSystem) {
      await this.viewDecisionInstanceLink(decisionInstanceId).click();
      return;
    }
    const normalizedDecisionInstanceId = decisionInstanceId.split('-')[0];
    const linkByName = this.page
      .getByRole('link', {
        name: new RegExp(
          `${escapeRegExp(decisionInstanceId)}|${escapeRegExp(normalizedDecisionInstanceId)}`,
        ),
      })
      .first();
    const linkByHref = this.page
      .locator(`a[href*="/decisions/${normalizedDecisionInstanceId}"]`)
      .first();
    await linkByName.or(linkByHref).click();
  }

  async gotoDecisionsPage(options?: {
    searchParams?: SearchParams;
  }): Promise<void> {
    if (!options?.searchParams) {
      await this.page.goto('/decisions');
      return;
    }

    const searchParams = new URLSearchParams();
    Object.entries(options.searchParams).forEach(([key, value]) => {
      if (value !== undefined) {
        searchParams.append(key, value);
      }
    });

    await this.page.goto(`/decisions?${searchParams.toString()}`);
  }

  async selectDecisionName(option: string): Promise<void> {
    if (!this.isDesignSystem) {
      const clearButton = this.decisionNameFilter
        .locator('..')
        .getByRole('button', {name: 'Clear selected item'});
      if (await clearButton.isVisible()) {
        await clearButton.click();
      }
    }
    await this.decisionNameFilter.click();
    await this.getOptionByName(option).click();
  }

  async selectVersion(option: string): Promise<void> {
    await this.decisionVersionFilter.click();
    await this.getOptionByName(option).click();
  }

  async assertDecisionNameOptionVisible(option: string): Promise<void> {
    await this.decisionNameFilter.click();
    if (this.isDesignSystem) {
      await this.page
        .getByPlaceholder('Search by decision name', {exact: true})
        .fill(option);
    } else {
      await this.decisionNameFilter.fill(option);
    }
    await expect(this.getOptionByName(option)).toBeVisible({timeout: 10_000});
    await this.page.keyboard.press('Escape');
  }

  async clickEvaluatedCheckbox(): Promise<void> {
    await this.filterRegion
      .locator('label')
      .filter({hasText: 'Evaluated'})
      .click();
  }

  async clickFailedCheckbox(): Promise<void> {
    await this.filterRegion
      .locator('label')
      .filter({hasText: 'Failed'})
      .click();
  }

  async displayOptionalFilter(filterName: OptionalFilter): Promise<void> {
    const menuItem = this.page.getByRole('menuitem', {
      name: this.isDesignSystem
        ? new RegExp(`^${escapeRegExp(filterName)}$`, 'i')
        : filterName,
    });
    // The "More Filters" click can be dropped under load, leaving the menu
    // closed so the item never renders; reopen until it is present, but do not
    // re-click once the menu is already open (that would toggle it shut).
    await expect(async () => {
      if (!(await menuItem.isVisible())) {
        await this.moreFiltersButton.click();
      }
      await expect(menuItem).toBeVisible({timeout: 5_000});
    }).toPass({timeout: 30_000});
    await menuItem.click();
  }

  async fillBusinessIdFilter(value: string): Promise<void> {
    await expect(this.businessIdFilter).toBeVisible();
    await expect(this.businessIdFilter).toBeEnabled();
    await this.businessIdFilter.click();
    await this.businessIdFilter.fill('');
    await this.businessIdFilter.pressSequentially(value);
    await expect(this.businessIdFilter).toHaveValue(value, {timeout: 30000});
  }

  async selectBusinessIdFilterType(
    operator: AdvancedStringFilterOperator,
  ): Promise<void> {
    await this.businessIdFilterType.click();
    await this.page.getByRole('option', {name: operator, exact: true}).click();
  }
}

export {OperateDecisionsPage};
