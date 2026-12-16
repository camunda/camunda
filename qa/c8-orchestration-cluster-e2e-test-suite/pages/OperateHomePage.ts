/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

class OperateHomePage {
  private page: Page;
  private readonly isDesignSystem: boolean;
  readonly operateBanner: Locator;
  readonly dashboardLink: Locator;
  readonly processesTab: Locator;
  readonly decisionsTab: Locator;
  readonly operationsMenuButton: Locator;
  readonly batchOperationsNavItem: Locator;
  readonly operationsLogNavItem: Locator;
  readonly informationDialog: Locator;
  readonly editVariableButton: Locator;
  readonly variableValueInput: Locator;
  readonly variableValueEditor: Locator;
  readonly saveVariableButton: Locator;
  readonly editVariableSpinner: Locator;
  readonly userMenuButton: Locator;
  readonly logoutButton: Locator;
  readonly openButton: Locator;
  readonly closeButton: Locator;
  readonly messageBanner: Locator;
  readonly applyButton: Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.isDesignSystem = isDesignSystem;
    this.operateBanner = isDesignSystem
      ? page
          .getByRole('navigation', {name: 'Camunda context'})
          .getByRole('link', {name: 'Operate', exact: true})
      : page.getByRole('link', {name: /^Camunda(?: logo)? Operate$/});
    this.dashboardLink = page.getByRole('link', {name: 'Dashboard'});
    this.processesTab = page.getByRole('link', {name: 'Processes'}).first();
    this.decisionsTab = page.getByRole('link', {name: 'Decisions'});
    // Matches the toggle before and after @camunda/design-system 0.81, because
    // this suite runs against the published SNAPSHOT image, not the PR build.
    this.operationsMenuButton = page
      .getByRole('button', {name: /^(Toggle )?Operations$/})
      .or(page.getByRole('link', {name: /^Operations$/}));
    this.batchOperationsNavItem = page.getByRole('link', {
      name: 'Batch operations',
    });
    this.operationsLogNavItem = page.getByRole('link', {
      name: 'Operations log',
    });
    this.informationDialog = page.getByRole('button', {
      name: 'Close this dialog',
    });
    this.editVariableButton = page.getByTestId('edit-variable-button');
    this.variableValueInput = page.getByTestId('edit-variable-value');
    this.variableValueEditor = page
      .getByRole('group')
      .filter({has: page.getByRole('textbox')});
    this.saveVariableButton = page.getByLabel('Save');
    this.editVariableSpinner = page
      .getByTestId('variable-operation-spinner')
      .locator('circle')
      .nth(1);
    this.userMenuButton = page.getByRole('button', {
      name: isDesignSystem ? /^(User menu|Settings$)/ : /^User menu/,
    });
    this.logoutButton = page.getByRole('menuitem', {name: /log out/i});
    this.openButton = isDesignSystem
      ? this.variableRow('testVariable').getByRole('button', {name: 'Open'})
      : page.getByTestId('variable-testVariable').getByLabel('Open');
    this.closeButton = page.getByRole('button', {name: 'Got it - Dismiss'});
    this.messageBanner = page.getByRole('button', {name: 'Close'});
    this.applyButton = page.getByRole('button', {name: 'Apply'});
  }

  private variableRow(name: string): Locator {
    return this.page
      .getByRole('table', {name: 'Variable List'})
      .getByRole('row')
      .filter({has: this.page.getByRole('cell', {name, exact: true})});
  }

  async clickProcessesTab(): Promise<void> {
    // The header nav re-renders during hydration, which can detach the link
    // mid-click; retry until the click lands.
    await expect(async () => {
      await this.processesTab.click({timeout: 10_000});
    }).toPass({timeout: 30_000});
  }

  async clickDashboardLink(): Promise<void> {
    await this.dashboardLink.click();
  }

  async clickDecisionsTab(): Promise<void> {
    await this.decisionsTab.click();
  }

  async clickEditVariableButton(variableName: string): Promise<void> {
    const editVariableButton = this.isDesignSystem
      ? this.variableRow(variableName).getByRole('button', {
          name: `Edit variable ${variableName}`,
        })
      : this.page.getByTestId(`variable-${variableName}`).getByLabel('Edit');
    await expect(editVariableButton).toBeVisible({
      timeout: 30000,
    });
    await editVariableButton.click();
  }

  async clickVariableValueInput(): Promise<void> {
    await this.variableValueInput.click();
  }

  async clearVariableValueInput(): Promise<void> {
    await expect(this.variableValueEditor).toBeVisible();
    await this.page.keyboard.press(
      this.isDesignSystem ? 'Control+A' : 'ControlOrMeta+A',
    );
    await this.page.keyboard.press('Backspace');
  }

  async fillVariableValueInput(newValue: string): Promise<void> {
    await expect(this.variableValueEditor).toBeVisible();
    await this.page.keyboard.insertText(newValue);
  }

  async clickSaveVariableButton(): Promise<void> {
    await this.saveVariableButton.click();
  }

  async logout(): Promise<void> {
    await this.userMenuButton.click();
    await this.logoutButton.click();
  }

  async clickMessageBanner(): Promise<void> {
    try {
      const button = this.messageBanner.or(this.closeButton).first();
      await expect(button).toBeVisible({timeout: 15000});
      await button.click();
    } catch {
      console.log('No banner or close button found to click');
    }
  }
}

export {OperateHomePage};
