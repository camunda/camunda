/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';
import {relativizePath, Paths} from 'utils/relativizePath';
import {defaultAssertionOptions} from '../utils/constants';
import {adminDialog, clickRowAction} from '../utils/adminUi';

export class IdentityMappingRulesPage {
  private page: Page;
  readonly mappingRulesList: Locator;
  readonly createMappingRuleButton: Locator;
  readonly mappingRuleRow: (rowName: string) => Locator;
  readonly editMappingRuleButton: (rowName: string) => Locator;
  readonly deleteMappingRuleButton: (rowName: string) => Locator;
  readonly editMappingRuleMenuItem: Locator;
  readonly deleteMappingRuleMenuItem: Locator;
  readonly createMappingRuleModal: Locator;
  readonly closeCreateMappingRuleModal: Locator;
  readonly createMappingRuleIdField: Locator;
  readonly createMappingRuleNameField: Locator;
  readonly createMappingRuleClaimNameField: Locator;
  readonly createMappingRuleClaimValueField: Locator;
  readonly createMappingRuleModalCancelButton: Locator;
  readonly createMappingRuleModalCreateButton: Locator;
  readonly editMappingRuleModal: Locator;
  readonly closeEditMappingRuleModal: Locator;
  readonly editMappingRuleIdField: Locator;
  readonly editMappingRuleNameField: Locator;
  readonly editMappingRuleClaimNameField: Locator;
  readonly editMappingRuleClaimValueField: Locator;
  readonly editMappingRuleModalCancelButton: Locator;
  readonly editMappingRuleModalUpdateButton: Locator;
  readonly deleteMappingRuleModal: Locator;
  readonly closeDeleteMappingRuleModal: Locator;
  readonly deleteMappingRuleModalCancelButton: Locator;
  readonly deleteMappingRuleModalDeleteButton: Locator;
  readonly emptyStateLocator: Locator;
  readonly usersNavItem: Locator;
  readonly rolesNavItem: Locator;
  readonly mappingRulesNavItem: Locator;
  readonly selectMappingRuleRow: (name: string) => Locator;
  readonly mappingRuleCell: (name: string) => Locator;

  constructor(page: Page) {
    this.page = page;
    this.mappingRulesList = page.getByRole('table');

    this.selectMappingRuleRow = (name) =>
      this.mappingRulesList.getByRole('row', {name: name});

    this.mappingRuleCell = (name) =>
      this.mappingRulesList.getByRole('cell', {name, exact: true});

    this.createMappingRuleButton = page.getByRole('button', {
      name: 'Create mapping rule',
      exact: true,
    });
    this.mappingRuleRow = (rowName) =>
      this.mappingRulesList.getByRole('row').filter({hasText: rowName});
    this.editMappingRuleButton = (rowName) =>
      this.mappingRuleRow(rowName).getByLabel('Edit');
    this.deleteMappingRuleButton = (rowName) =>
      this.mappingRuleRow(rowName).getByRole('button', {
        name: 'Delete',
        exact: true,
      });
    this.editMappingRuleMenuItem = page.getByRole('menuitem', {
      name: 'Edit',
      exact: true,
    });
    this.deleteMappingRuleMenuItem = page.getByRole('menuitem', {
      name: 'Delete',
      exact: true,
    });

    this.createMappingRuleModal = page.getByRole('dialog', {
      name: 'Create new mapping rule',
      exact: true,
    });
    this.closeCreateMappingRuleModal = this.createMappingRuleModal.getByRole(
      'button',
      {
        name: 'Close',
      },
    );
    this.createMappingRuleIdField = this.createMappingRuleModal.getByRole(
      'textbox',
      {
        name: 'Mapping rule ID',
      },
    );
    this.createMappingRuleNameField = this.createMappingRuleModal.getByRole(
      'textbox',
      {
        name: 'Mapping rule name',
        exact: true,
      },
    );
    this.createMappingRuleClaimNameField =
      this.createMappingRuleModal.getByRole('textbox', {name: 'Claim name'});
    this.createMappingRuleClaimValueField =
      this.createMappingRuleModal.getByRole('textbox', {name: 'Claim value'});
    this.createMappingRuleModalCancelButton = this.createMappingRuleModal
      .getByRole('button', {name: 'Cancel'})
      .filter({hasText: 'Cancel'});
    this.createMappingRuleModalCreateButton =
      this.createMappingRuleModal.getByRole('button', {
        name: 'Create mapping rule',
        exact: true,
      });

    this.editMappingRuleModal = page.getByRole('dialog', {
      name: 'Edit mapping rule',
    });
    this.closeEditMappingRuleModal = this.editMappingRuleModal.getByRole(
      'button',
      {
        name: 'Close',
      },
    );
    this.editMappingRuleIdField = this.editMappingRuleModal.getByRole(
      'textbox',
      {
        name: 'Mapping rule ID',
      },
    );
    this.editMappingRuleNameField = this.editMappingRuleModal.getByRole(
      'textbox',
      {
        name: 'Mapping rule name',
        exact: true,
      },
    );
    this.editMappingRuleClaimNameField = this.editMappingRuleModal.getByRole(
      'textbox',
      {name: 'Claim name'},
    );
    this.editMappingRuleClaimValueField = this.editMappingRuleModal.getByRole(
      'textbox',
      {name: 'Claim value'},
    );
    this.editMappingRuleModalCancelButton = this.editMappingRuleModal
      .getByRole('button', {name: 'Cancel'})
      .filter({hasText: 'Cancel'});
    this.editMappingRuleModalUpdateButton = this.editMappingRuleModal.getByRole(
      'button',
      {name: 'Update mapping rule', exact: true},
    );

    this.deleteMappingRuleModal = adminDialog(page, 'Delete mapping rule', {
      exact: true,
    });
    this.closeDeleteMappingRuleModal = this.deleteMappingRuleModal.getByRole(
      'button',
      {
        name: 'Close',
      },
    );
    this.deleteMappingRuleModalCancelButton =
      this.deleteMappingRuleModal.getByRole('button', {name: 'Cancel'});
    this.deleteMappingRuleModalDeleteButton =
      this.deleteMappingRuleModal.getByRole('button', {
        name: /^Delete( mapping rule)?$/,
      });

    this.emptyStateLocator = page.getByText(
      /^No mapping rules (found\.|created yet)$/,
    );
    this.usersNavItem = page.getByText('Users');
    this.rolesNavItem = page.getByText('Roles');
    this.mappingRulesNavItem = page.getByText('Mapping rules');
  }

  async navigateToMappingRules() {
    await this.page.goto(relativizePath(Paths.mappingRules()));
  }

  async createMappingRule(
    mappingRuleId: string,
    mappingRuleName: string,
    claimName: string,
    claimValue: string,
  ) {
    await this.createMappingRuleButton.click();
    await expect(this.createMappingRuleModal).toBeVisible();
    await this.createMappingRuleIdField.fill(mappingRuleId);
    await this.createMappingRuleNameField.fill(mappingRuleName);
    await this.createMappingRuleClaimNameField.fill(claimName);
    await this.createMappingRuleClaimValueField.fill(claimValue);

    await this.createMappingRuleModalCreateButton.click();
    await expect(this.createMappingRuleModal).toBeHidden();
  }

  async editMappingRule(
    currentName: string,
    newName: string,
    newClaimName?: string,
    newClaimValue?: string,
  ) {
    await clickRowAction(
      this.mappingRuleRow(currentName),
      this.editMappingRuleButton(currentName),
      this.editMappingRuleMenuItem,
    );
    await expect(this.editMappingRuleModal).toBeVisible();
    await this.editMappingRuleNameField.fill(newName);
    if (newClaimName) {
      await this.editMappingRuleClaimNameField.fill(newClaimName);
    }
    if (newClaimValue) {
      await this.editMappingRuleClaimValueField.fill(newClaimValue);
    }
    await this.editMappingRuleModalUpdateButton.click();
    await expect(this.editMappingRuleModal).toBeHidden();
  }

  async deleteMappingRule(mappingRuleName: string) {
    await expect(async () => {
      await clickRowAction(
        this.mappingRuleRow(mappingRuleName),
        this.deleteMappingRuleButton(mappingRuleName),
        this.deleteMappingRuleMenuItem,
        5000,
      );
    }).toPass(defaultAssertionOptions);
    await expect(this.deleteMappingRuleModal).toBeVisible();
    await this.deleteMappingRuleModalDeleteButton.click();
    await expect(this.deleteMappingRuleModal).toBeHidden();
  }
}
