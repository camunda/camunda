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
import {adminDialog, clickRowAction, escapeRegExp} from '../utils/adminUi';
import {
  findLocatorInPaginatedList,
  waitForItemInList,
} from '../utils/waitForItemInList';

export class IdentityGroupsPage {
  private page: Page;
  readonly groupsList: Locator;
  readonly assignedUsersList: Locator;
  readonly createGroupButton: Locator;
  readonly groupRow: (rowName: string) => Locator;
  readonly editGroupButton: (rowName: string) => Locator;
  readonly deleteGroupButton: (rowName: string) => Locator;
  readonly editGroupMenuItem: Locator;
  readonly deleteGroupMenuItem: Locator;
  readonly createGroupModal: Locator;
  readonly closeCreateGroupModal: Locator;
  readonly createGroupIdField: Locator;
  readonly createNameField: Locator;
  readonly createDescriptionField: Locator;
  readonly createGroupModalCancelButton: Locator;
  readonly createGroupModalCreateButton: Locator;
  readonly editGroupModal: Locator;
  readonly closeEditGroupModal: Locator;
  readonly editNameField: Locator;
  readonly editDescriptionField: Locator;
  readonly editGroupModalCancelButton: Locator;
  readonly editGroupModalUpdateButton: Locator;
  readonly deleteGroupModal: Locator;
  readonly closeDeleteGroupModal: Locator;
  readonly deleteGroupModalCancelButton: Locator;
  readonly deleteGroupModalDeleteButton: Locator;
  readonly emptyStateLocator: Locator;
  readonly assignUserButton: Locator;
  readonly assignUserModal: Locator;
  readonly searchBox: Locator;
  readonly searchBoxResult: Locator;
  readonly assignUserButtonModal: Locator;
  readonly selectGroupRow: (name: string) => Locator;
  readonly groupCell: (name: string) => Locator;
  readonly groupsHeading: Locator;

  constructor(page: Page) {
    this.page = page;
    this.groupsList = page.getByRole('table');
    // The members table on a group's detail page.
    this.assignedUsersList = page.getByRole('table');

    this.selectGroupRow = (name) =>
      this.groupsList.getByRole('row', {name: name});

    this.groupCell = (name) =>
      this.groupsList.getByRole('cell', {name, exact: true});

    this.createGroupButton = page.getByRole('button', {
      name: /Create( a)? group/,
    });

    this.groupRow = (rowName) =>
      this.groupsList.getByRole('row').filter({hasText: rowName});
    this.editGroupButton = (rowName) =>
      this.groupRow(rowName).getByLabel('Edit');
    // Delete is labelled by its visible text; only Edit is icon-only with an aria-label.
    this.deleteGroupButton = (rowName) =>
      this.groupRow(rowName).getByRole('button', {name: 'Delete', exact: true});
    this.editGroupMenuItem = page.getByRole('menuitem', {name: 'Edit group'});
    this.deleteGroupMenuItem = page.getByRole('menuitem', {
      name: 'Delete group',
    });

    this.createGroupModal = page.getByRole('dialog', {
      name: 'Create group',
    });
    this.closeCreateGroupModal = this.createGroupModal.getByRole('button', {
      name: 'Close',
    });
    this.createGroupIdField = this.createGroupModal.getByRole('textbox', {
      name: 'Group ID',
    });
    this.createNameField = this.createGroupModal.getByRole('textbox', {
      name: 'Group name',
    });
    this.createDescriptionField = this.createGroupModal.getByRole('textbox', {
      name: 'Description',
    });
    this.createGroupModalCancelButton = this.createGroupModal.getByRole(
      'button',
      {
        name: 'Cancel',
      },
    );
    this.createGroupModalCreateButton = this.createGroupModal.getByRole(
      'button',
      {
        name: 'Create group',
      },
    );

    this.editGroupModal = page.getByRole('dialog', {
      name: 'Edit group',
    });
    this.closeEditGroupModal = this.editGroupModal.getByRole('button', {
      name: 'Close',
    });
    this.editNameField = this.editGroupModal.getByRole('textbox', {
      name: 'Group name',
    });
    this.editDescriptionField = this.editGroupModal.getByRole('textbox', {
      name: 'Description',
    });
    this.editGroupModalCancelButton = this.editGroupModal.getByRole('button', {
      name: 'Cancel',
    });
    this.editGroupModalUpdateButton = this.editGroupModal.getByRole('button', {
      name: /^(Edit|Update) group$/,
    });

    this.deleteGroupModal = adminDialog(page, 'Delete group');
    this.closeDeleteGroupModal = this.deleteGroupModal.getByRole('button', {
      name: 'Close',
    });
    this.deleteGroupModalCancelButton = this.deleteGroupModal.getByRole(
      'button',
      {
        name: 'Cancel',
      },
    );
    this.deleteGroupModalDeleteButton = this.deleteGroupModal.getByRole(
      'button',
      {
        name: 'Delete group',
      },
    );
    this.emptyStateLocator = page.getByText('No groups created yet');
    this.assignUserButton = page.getByRole('button', {name: 'Assign user'});
    this.assignUserModal = page.getByRole('dialog', {name: 'Assign user'});
    // On the new design system the assign-user field is a cmdk combobox. The
    // groups modal uses `UserMultiSelect`'s default placeholder, so the
    // accessible name is "Search by username" -- not the "Search by Username
    // or Name" the roles modal overrides it to.
    this.searchBox = this.assignUserModal.getByRole('combobox');
    // Results portal outside the dialog (DS #496), so scope them to the page.
    this.searchBoxResult = page.getByRole('listbox');
    this.assignUserButtonModal = this.assignUserModal.getByRole('button', {
      name: /^assign user$/i,
    });
    this.groupsHeading = this.page.getByRole('heading', {name: 'Groups'});
  }

  async navigateToGroups() {
    await this.page.goto(relativizePath(Paths.groups()));
  }

  async createGroup(groupId: string, groupName: string, description?: string) {
    await this.createGroupButton.click();
    await this.createGroupIdField.fill(groupId);
    await this.createNameField.fill(groupName);
    if (description) {
      await this.createDescriptionField.fill(description);
    }
    await this.createGroupModalCreateButton.click();
    await expect(this.createGroupModal).toBeHidden();
  }

  async editGroup(
    currentName: string,
    newName: string,
    newDescription?: string,
  ) {
    await clickRowAction(
      this.groupRow(currentName),
      this.editGroupButton(currentName),
      this.editGroupMenuItem,
    );
    await expect(this.editGroupModal).toBeVisible();
    await this.editNameField.fill(newName);
    if (newDescription) {
      await this.editDescriptionField.fill(newDescription);
    }
    await this.editGroupModalUpdateButton.click();
    await expect(this.editGroupModal).toBeHidden();
  }

  async deleteGroup(groupName: string) {
    const group = this.groupCell(groupName);
    await waitForItemInList(this.page, group, {
      clickNext: true,
      timeout: 30000,
    });
    await expect(async () => {
      await this.groupsHeading.click();
      await clickRowAction(
        this.groupRow(groupName),
        this.deleteGroupButton(groupName),
        this.deleteGroupMenuItem,
      );
    }).toPass(defaultAssertionOptions);
    await expect(this.deleteGroupModal).toBeVisible();
    await this.deleteGroupModalDeleteButton.click();
    await expect(this.deleteGroupModal).toBeHidden();
  }

  async clickGroupId(groupName: string) {
    await findLocatorInPaginatedList(this.page, this.groupCell(groupName));
    await this.selectGroupRow(groupName).click();
  }

  async assignUserToGroup(userName: string, userEmail: string) {
    await this.assignUserButton.click();
    await expect(this.assignUserModal).toBeVisible();
    // The MultiSelect trigger is a div: open it, then type in the search box.
    await this.searchBox.click();
    await this.page.locator('[data-slot="command-input"]').fill(userName);
    const option = this.searchBoxResult
      .getByRole('option')
      .filter({
        hasText: new RegExp(
          `${escapeRegExp(userName)}|${escapeRegExp(userEmail)}`,
        ),
      })
      .first();
    await expect(option).toBeVisible({timeout: 30000});
    await option.click({timeout: 20000});
    // The open popover covers the confirm button; Escape closes it, not the dialog.
    await this.page.keyboard.press('Escape');
    await expect(this.searchBoxResult).toBeHidden();
    await this.assignUserButtonModal.click();
    await expect(this.assignUserModal).toBeHidden();
    // Wait for the member row rather than sleeping for a fixed 8s: both
    // callers navigate away immediately afterwards, so the assignment has to
    // be observable before returning.
    await waitForItemInList(
      this.page,
      this.assignedUsersList
        .getByRole('row')
        .filter({hasText: userName})
        .getByRole('cell')
        .first(),
      {timeout: 60000},
    );
  }
}
