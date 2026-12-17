/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {Locator, Page} from '@playwright/test';

import {EntityList} from './components/EntityList';

// The start page ("Dashboards") listing every process with its owner and KPIs.
export class ProcessesPage {
  readonly list: EntityList;
  readonly configureDialog: Locator;
  readonly ownerSearch: Locator;
  readonly saveButton: Locator;

  constructor(private readonly page: Page) {
    this.list = new EntityList(page, page.getByRole('main'));
    this.configureDialog = page.getByRole('dialog', {name: 'Configure process'});
    this.ownerSearch = this.configureDialog.getByRole('combobox', {name: 'Process owner'});
    this.saveButton = this.configureDialog.getByRole('button', {name: 'Save', exact: true});
  }

  async goto(): Promise<void> {
    await this.page.goto('/');
  }

  async configure(processName: string): Promise<void> {
    await this.list.inlineRowAction(processName, 'Configure');
  }

  // Types into the owner search and resolves once the user lookup answered for the full text.
  async searchOwner(text: string): Promise<void> {
    await Promise.all([
      this.page.waitForResponse(
        (response) =>
          response.url().includes('/api/identity/search') &&
          new URL(response.url()).searchParams.get('terms') === text
      ),
      this.ownerSearch.pressSequentially(text),
    ]);
  }

  // The first option only echoes the typed text; a search result also carries the email address.
  foundUser(email: string): Locator {
    return this.page.getByRole('option', {name: new RegExp(escapeRegExp(email) + '$')}).last();
  }

  typedText(text: string): Locator {
    return this.page.getByRole('option', {name: text, exact: true});
  }

  async clearOwner(): Promise<void> {
    await this.configureDialog.getByRole('button', {name: 'Clear selected item'}).click();
  }
}

function escapeRegExp(text: string): string {
  return text.replace(/[.*+?^${}()|[\]\\]/g, '\\$&');
}
