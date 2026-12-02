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
import {waitForItemInList} from 'utils/waitForItemInList';
import {adminDialog, clickRowAction} from 'utils/adminUi';

export class IdentityTenantsPage {
  private page: Page;
  readonly tenantsList: Locator;
  readonly assignedUsersList: Locator;
  readonly createTenantButton: Locator;
  readonly editTenantButton: (rowName: string) => Locator;
  readonly deleteTenantButton: (rowName: string) => Locator;
  readonly editTenantMenuItem: Locator;
  readonly deleteTenantMenuItem: Locator;
  readonly tenantCreatedHeading: Locator;
  readonly tenantCreatedDismissButton: Locator;
  readonly removeUserMenuItem: Locator;
  readonly createTenantModal: Locator;
  readonly closeCreateTenantModal: Locator;
  readonly tenantFieldId: Locator;
  readonly tenantNameField: Locator;
  readonly tenantDescriptionField: Locator;
  readonly createTenantModalCancelButton: Locator;
  readonly createTenantModalButton: Locator;
  readonly editTenantModal: Locator;
  readonly editTenantNameField: Locator;
  readonly editTenantDescriptionField: Locator;
  readonly editTenantModalButton: Locator;
  readonly deleteTenantModal: Locator;
  readonly closeDeleteTenantModal: Locator;
  readonly deleteTenantModalCancelButton: Locator;
  readonly deleteTenantModalDeleteButton: Locator;
  readonly assignUserButton: Locator;
  readonly assignUserModal: Locator;
  readonly assignUserSearchbox: Locator;
  readonly assignUserSearchboxResult: Locator;
  readonly assignUserOption: (username: string) => Locator;
  readonly confirmAssignmentButton: Locator;
  readonly openTenantDetails: (rowName: string) => Locator;
  readonly removeUserButton: (rowName: string) => Locator;
  readonly removeUserModal: Locator;
  readonly confirmRemoveUserButton: Locator;
  readonly usersEmptyState: Locator;
  readonly userRow: (userName: string) => Locator;
  readonly tenantCell: (tenantName: string) => Locator;
  readonly tenantRow: (tenantName: string) => Locator;
  readonly tenantsHeading: Locator;

  constructor(page: Page) {
    this.page = page;

    this.tenantsList = page.getByRole('table');
    this.assignedUsersList = page.getByRole('table');
    this.createTenantButton = page.getByRole('button', {
      name: 'Create tenant',
    });
    this.editTenantButton = (rowName) =>
      this.tenantsList.getByRole('row', {name: rowName}).getByLabel('Edit');
    this.deleteTenantButton = (rowName) =>
      this.tenantsList
        .getByRole('row', {name: rowName})
        .getByRole('button', {name: 'Delete', exact: true});
    this.editTenantMenuItem = page.getByRole('menuitem', {
      name: 'Edit',
      exact: true,
    });
    this.deleteTenantMenuItem = page.getByRole('menuitem', {
      name: 'Delete',
      exact: true,
    });
    this.removeUserMenuItem = page.getByRole('menuitem', {
      name: 'Remove user',
      exact: true,
    });
    this.tenantCreatedHeading = page.getByRole('heading', {
      name: 'Tenant created',
    });
    this.tenantCreatedDismissButton = page.getByRole('button', {
      name: 'Got it',
    });

    this.createTenantModal = page.getByRole('dialog', {
      name: /^Create (new )?tenant$/,
    });
    this.closeCreateTenantModal = this.createTenantModal.getByRole('button', {
      name: 'Close',
    });
    this.tenantFieldId = this.createTenantModal.getByRole('textbox', {
      name: 'Tenant ID',
    });
    this.tenantNameField = this.createTenantModal.getByRole('textbox', {
      name: 'Tenant name',
      exact: true,
    });
    this.tenantDescriptionField = this.createTenantModal.getByRole('textbox', {
      name: 'Description',
    });
    this.createTenantModalCancelButton = this.createTenantModal.getByRole(
      'button',
      {name: 'Cancel'},
    );
    this.createTenantModalButton = this.createTenantModal.getByRole('button', {
      name: /^Create( tenant)?$/,
    });
    this.editTenantModal = page.getByRole('dialog', {
      name: 'Edit tenant',
    });
    this.editTenantNameField = this.editTenantModal.getByRole('textbox', {
      name: 'Tenant name',
      exact: true,
    });
    this.editTenantDescriptionField = this.editTenantModal.getByRole(
      'textbox',
      {
        name: 'Description',
      },
    );
    this.editTenantModalButton = this.editTenantModal.getByRole('button', {
      name: 'Edit tenant',
      exact: true,
    });

    this.deleteTenantModal = adminDialog(page, 'Delete tenant');
    this.closeDeleteTenantModal = this.deleteTenantModal.getByRole('button', {
      name: 'Close',
    });
    this.deleteTenantModalCancelButton = this.deleteTenantModal.getByRole(
      'button',
      {name: 'Cancel'},
    );
    this.deleteTenantModalDeleteButton = this.deleteTenantModal.getByRole(
      'button',
      {name: /^Delete( tenant)?$/},
    );

    this.openTenantDetails = (rowName) =>
      page.getByRole('cell', {name: rowName});
    this.assignUserButton = page.getByRole('button', {
      name: 'Assign user',
    });
    this.assignUserModal = page.getByRole('dialog', {
      name: 'Assign user',
    });
    this.assignUserSearchbox = this.assignUserModal.getByRole('combobox');
    this.assignUserSearchboxResult = page.getByRole('listbox');
    this.assignUserOption = (username) =>
      this.assignUserSearchboxResult
        .getByRole('option')
        .filter({hasText: username})
        .first();
    this.confirmAssignmentButton = this.assignUserModal.getByRole('button', {
      name: /^assign user$/i,
    });
    this.usersEmptyState = page.getByText(
      'No users assigned to this tenant yet',
    );
    this.removeUserButton = (rowName) =>
      page
        .getByRole('row', {name: rowName})
        .getByRole('button', {name: 'Remove'});
    this.userRow = (userName) =>
      this.tenantsList.getByRole('row', {name: userName});
    this.tenantCell = (tenantName) =>
      this.tenantsList.getByRole('cell', {name: tenantName});
    this.tenantRow = (tenantName) =>
      this.tenantsList.getByRole('row', {name: tenantName});

    this.removeUserModal = adminDialog(page, 'Remove user');
    this.confirmRemoveUserButton = this.removeUserModal.getByRole('button', {
      name: 'Remove user',
    });
    this.tenantsHeading = this.page.getByRole('heading', {name: 'Tenants'});
  }

  async navigateToTenants() {
    await this.page.goto(relativizePath(Paths.tenants()));
  }

  async fillTenantId(tenantId: string) {
    await this.tenantFieldId.fill(tenantId);
  }

  async fillTenantName(name: string) {
    await this.tenantNameField.fill(name);
  }

  async fillTenantDescription(description: string) {
    await this.tenantDescriptionField.fill(description);
  }

  async fillAssignUserSearch(username: string) {
    // The MultiSelect trigger is a div: open it, then type in the search box.
    await this.assignUserSearchbox.click();
    await this.page.locator('[data-slot="command-input"]').fill(username);
  }

  async assignUserToTenant(user: {id: string}) {
    await this.assignUserButton.click();
    await expect(this.assignUserModal).toBeVisible();
    // The assign-user search filters users by `username` and renders the
    // username as the option title, so `user.id` drives both steps.
    await this.fillAssignUserSearch(user.id);
    const userOption = this.assignUserOption(user.id);
    await expect(userOption).toBeVisible({timeout: 30000});
    await userOption.click();
    // The open popover covers the confirm button; Escape closes it, not the dialog.
    await this.page.keyboard.press('Escape');
    await expect(this.assignUserSearchboxResult).toBeHidden();
    // The assign-user search is debounced + server-driven, so the option can
    // outlast the 10s default actionTimeout on a loaded cluster.
    await this.confirmAssignmentButton.click();
    await expect(this.assignUserModal).toBeHidden();
    await waitForItemInList(
      this.page,
      this.assignedUsersList.getByRole('cell', {name: user.id, exact: true}),
      {timeout: 30000},
    );
  }

  async removeUserFromTenant(userName: string) {
    await clickRowAction(
      this.userRow(userName),
      this.removeUserButton(userName),
      this.removeUserMenuItem,
    );
    await expect(this.removeUserModal).toBeVisible();
    await this.confirmRemoveUserButton.click();
    await expect(this.removeUserModal).toBeHidden();
  }

  async deleteTenant(tenantName: string) {
    await expect(async () => {
      await this.tenantsHeading.click();
      await clickRowAction(
        this.tenantRow(tenantName),
        this.deleteTenantButton(tenantName),
        this.deleteTenantMenuItem,
      );
    }).toPass(defaultAssertionOptions);

    await expect(this.deleteTenantModal).toBeVisible();
    await this.deleteTenantModalDeleteButton.click();
    await expect(this.deleteTenantModal).toBeHidden();
  }

  async editTenant(
    currentName: string,
    updatedName: string,
    updatedDescription?: string,
  ) {
    await expect(async () => {
      await this.tenantsHeading.click();
      await clickRowAction(
        this.tenantRow(currentName),
        this.editTenantButton(currentName),
        this.editTenantMenuItem,
      );
    }).toPass(defaultAssertionOptions);

    await expect(this.editTenantModal).toBeVisible();
    await this.editTenantNameField.fill(updatedName);
    if (updatedDescription) {
      await this.editTenantDescriptionField.fill(updatedDescription);
    }
    await this.editTenantModalButton.click();
    await expect(this.editTenantModal).toBeHidden();
  }

  async createTenant(tenant: {
    tenantId: string;
    name: string;
    description: string;
  }) {
    await this.createTenantButton.click();
    await expect(this.createTenantModal).toBeVisible();
    await this.fillTenantId(tenant.tenantId);
    await this.fillTenantName(tenant.name);
    await this.fillTenantDescription(tenant.description);
    await this.createTenantModalButton.click();
    await expect(this.createTenantModal).toBeHidden();
    if (await this.tenantCreatedDismissButton.isVisible()) {
      await this.tenantCreatedDismissButton.click();
      await expect(this.tenantCreatedHeading).toBeHidden();
    }
  }
}
