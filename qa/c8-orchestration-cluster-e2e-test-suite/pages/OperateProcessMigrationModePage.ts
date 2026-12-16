/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

export class OperateProcessMigrationModePage {
  private page: Page;
  private readonly isDesignSystem: boolean;
  readonly nextButton: Locator;
  readonly confirmButton: Locator;
  readonly migrationConfirmationInput: Locator;
  readonly migrationConfirmationButton: Locator;
  readonly targetProcessCombobox: Locator;
  readonly targetVersionDropdown: Locator;
  readonly modificationConfirmationInput: Locator;
  readonly summaryNotification: Locator;
  readonly listedOptions: Locator;

  constructor(page: Page, isDesignSystem = true) {
    this.page = page;
    this.isDesignSystem = isDesignSystem;
    this.nextButton = this.page.getByRole('button', {name: 'Next'});
    this.confirmButton = this.page.getByRole('button', {name: 'Confirm'});
    this.migrationConfirmationInput = isDesignSystem
      ? page.getByLabel('Type MIGRATE to confirm')
      : page.getByRole('dialog').locator('input');
    this.migrationConfirmationButton = (
      isDesignSystem
        ? page.getByRole('dialog', {name: 'Migration confirmation'})
        : page.getByLabel('Migration confirmation')
    ).getByRole('button', {name: 'Confirm'});
    this.targetProcessCombobox = page.getByRole('combobox', {
      name: 'Target',
      exact: true,
    });
    this.targetVersionDropdown = page.getByRole('combobox', {
      name: 'Target Version',
    });
    this.modificationConfirmationInput = page.locator(
      '#modification-confirmation',
    );
    this.summaryNotification = page.getByRole('main').getByRole('status');
    this.listedOptions = page.getByRole('listbox').getByRole('option');
  }

  /**
   * Resolves once Operate has fetched the active versions of the source's own
   * process. The target list merges that query with a separate one for other
   * processes, so either can render first.
   */
  waitForSameProcessTargets(processDefinitionId: string): Promise<unknown> {
    return this.page.waitForResponse((response) => {
      const request = response.request();
      if (
        request.method() !== 'POST' ||
        !response.url().includes('/process-definitions/search')
      ) {
        return false;
      }
      const filter = request.postDataJSON()?.filter ?? {};
      return (
        filter.processDefinitionId === processDefinitionId &&
        filter.state === 'ACTIVE'
      );
    });
  }

  async searchTargetProcess(text: string): Promise<void> {
    await this.targetProcessCombobox.click();
    await this.targetProcessCombobox.fill(text);
  }

  async expectTargetProcessSelected(name: string): Promise<void> {
    if (!this.isDesignSystem) {
      await expect(this.targetProcessCombobox).toHaveValue(name);
      return;
    }
    await expect(this.targetProcessCombobox).toHaveText(name);
  }

  async confirmTargetProcess(name: string): Promise<void> {
    if (!this.isDesignSystem) {
      await this.targetProcessCombobox.click();
      await this.getOptionByName(name).click();
      return;
    }
    await expect(this.targetProcessCombobox).toHaveText(name);
  }

  async clickTargetVersionDropdown(): Promise<void> {
    await this.targetVersionDropdown.click();
  }

  getOptionByName(name: string): Locator {
    return this.page.getByRole('option', {name, exact: true});
  }

  async selectTargetVersion(version: string): Promise<void> {
    await this.getOptionByName(version).click();
  }

  async clickNextButton(): Promise<void> {
    await this.nextButton.click();
  }

  async clickConfirmButton(): Promise<void> {
    await this.confirmButton.click();
  }

  async fillMigrationConfirmation(text: string): Promise<void> {
    await this.migrationConfirmationInput.fill(text);
  }

  async clickMigrationConfirmationButton(): Promise<void> {
    await this.migrationConfirmationButton.click();
  }

  async migrateProcessToVersion(version: string): Promise<void> {
    await this.clickTargetVersionDropdown();
    await this.selectTargetVersion(version);
    await this.clickNextButton();
    await this.clickConfirmButton();
    await this.fillMigrationConfirmation('MIGRATE');
    await this.clickMigrationConfirmationButton();
  }

  async completeProcessInstanceMigration(): Promise<void> {
    await this.clickNextButton();
    await this.clickConfirmButton();
    await this.fillMigrationConfirmation('MIGRATE');
    await this.clickMigrationConfirmationButton();
  }

  async mapFlowNode(
    sourceFlowNodeName: string,
    targetFlowNodeName: string,
  ): Promise<void> {
    if (!this.isDesignSystem) {
      await this.page
        .getByLabel(`Target element for ${sourceFlowNodeName}`, {exact: true})
        .selectOption({label: targetFlowNodeName});
      return;
    }
    await this.page
      .getByRole('combobox', {
        name: `Target element for ${sourceFlowNodeName}`,
        exact: true,
      })
      .click();
    await this.getOptionByName(targetFlowNodeName).click();
  }

  async verifyFlowNodeMappings(
    mappings: Array<{label: string | RegExp; targetName: string}>,
  ): Promise<void> {
    for (const {label, targetName} of mappings) {
      if (!this.isDesignSystem) {
        await expect(
          this.page.getByLabel(label).locator('option:checked'),
        ).toHaveText(targetName);
        continue;
      }
      await expect(this.page.getByLabel(label)).toHaveText(targetName);
    }
  }

  async verifySummaryNotification({
    instanceCount,
    sourceBpmnProcessId,
    sourceVersion,
    targetBpmnProcessId,
    targetVersion,
  }: {
    instanceCount: number;
    sourceBpmnProcessId: string;
    sourceVersion: string;
    targetBpmnProcessId: string;
    targetVersion: string;
  }): Promise<void> {
    const instanceWord =
      instanceCount === 1 ? 'process instance' : 'process instances';
    await expect(this.summaryNotification).toContainText(
      `You are about to migrate ${instanceCount} ${instanceWord} from the process definition: ${sourceBpmnProcessId} - version ${sourceVersion} to the process definition: ${targetBpmnProcessId} - version ${targetVersion}`,
    );
  }
}
