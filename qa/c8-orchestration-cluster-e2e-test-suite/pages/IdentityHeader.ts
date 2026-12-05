/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Page, Locator, expect} from '@playwright/test';

export class IdentityHeader {
  readonly page: Page;
  readonly userMenuButton: Locator;
  readonly logoutButton: Locator;
  readonly rolesTab: Locator;
  readonly tenantsTab: Locator;
  readonly authorizationsTab: Locator;
  readonly usersTab: Locator;
  readonly groupsTab: Locator;
  readonly globalTaskListenersTab: Locator;

  constructor(page: Page) {
    this.page = page;
    this.userMenuButton = page
      .getByRole('button', {name: /^User menu/})
      .or(page.getByRole('button', {name: 'Settings', exact: true}));
    this.logoutButton = page.getByRole('menuitem', {name: /log out/i});
    // The unified Admin can show another "Roles" link in a nav, so take the first.
    this.rolesTab = page
      .locator('nav a')
      .filter({hasText: /^Roles$/})
      .first();
    this.tenantsTab = page.locator('nav a').filter({hasText: /^Tenants$/});
    this.authorizationsTab = page
      .locator('nav a')
      .filter({hasText: /^Authorizations$/});
    this.usersTab = page.locator('nav a').filter({hasText: /^Users$/});
    this.authorizationsTab = page
      .locator('nav a')
      .filter({hasText: /^Authorizations$/});
    this.groupsTab = page.locator('nav a').filter({hasText: /^Groups$/});
    this.globalTaskListenersTab = page
      .locator('nav a')
      .filter({hasText: /^Global user task listeners$/i});
  }

  async logout() {
    await this.userMenuButton.click();
    await this.logoutButton.click();
    await expect(this.page.getByText('logged out...')).toBeVisible({
      timeout: 15000,
    });
    await expect(this.page.getByText('logged out...')).not.toBeVisible({
      timeout: 15000,
    });
    await this.page.waitForURL(/login/, {timeout: 30000});
  }

  async navigateToRoles() {
    await this.rolesTab.click();
  }

  async navigateToTenants() {
    await this.tenantsTab.click();
  }

  async navigateToAuthorizations() {
    await this.authorizationsTab.click();
  }

  async navigateToUsers() {
    await this.usersTab.click();
  }

  async navigateToGroups() {
    await this.groupsTab.click();
  }

  async navigateToGlobalTaskListeners() {
    await this.globalTaskListenersTab.click();
  }
}
