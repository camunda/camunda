/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

// Baseline of every feature that asks the identity provider who a user is: process owners,
// collection members and alert recipients. Self-managed Optimize resolves them through Management
// Identity today; these tests pin what a user sees so the lookup can be replaced without changing
// it (camunda/camunda#72056).

import {expect, test} from '../fixtures';
import {INCIDENT_PROCESS, ORDER_PROCESS, USERS} from '../seed/dataset';

const UNKNOWN_USER = 'nobody';
const UNKNOWN_EMAIL = 'stranger@example.com';
const NOT_FOUND = 'The server could not find the requested resource.';

test.describe('process owner', () => {
  test.afterEach(async ({api}) => {
    await api.setProcessOwner(ORDER_PROCESS.key, null);
    await api.setProcessOwner(INCIDENT_PROCESS.key, null);
  });

  test('set and remove an owner found by name', async ({processesPage}) => {
    const {john} = USERS;
    await processesPage.goto();
    await processesPage.configure(ORDER_PROCESS.name);
    await processesPage.searchOwner(john.username);
    await processesPage.foundUser(john.email).click();
    await processesPage.saveButton.click();
    await expect(processesPage.configureDialog).toBeHidden();
    await expect(processesPage.list.row(ORDER_PROCESS.name)).toContainText(john.username);

    await processesPage.configure(ORDER_PROCESS.name);
    await expect(processesPage.ownerSearch).toHaveValue(john.username);
    await processesPage.clearOwner();
    await processesPage.saveButton.click();
    await expect(processesPage.configureDialog).toBeHidden();
    await expect(processesPage.list.row(ORDER_PROCESS.name)).not.toContainText(john.username);
  });

  test('find an owner by email address', async ({processesPage}) => {
    const {john} = USERS;
    await processesPage.goto();
    await processesPage.configure(INCIDENT_PROCESS.name);
    await processesPage.searchOwner(john.email);
    await processesPage.foundUser(john.email).click();
    await processesPage.saveButton.click();
    await expect(processesPage.configureDialog).toBeHidden();
    await expect(processesPage.list.row(INCIDENT_PROCESS.name)).toContainText(john.username);
  });

  test('refuse a typed owner the user lookup does not know', async ({page, processesPage}) => {
    await processesPage.goto();
    await processesPage.configure(ORDER_PROCESS.name);
    await processesPage.searchOwner(UNKNOWN_USER);
    await expect(page.getByRole('option')).toHaveCount(1);
    await processesPage.typedText(UNKNOWN_USER).click();

    await expect(page.getByText(NOT_FOUND)).toBeVisible();
    await expect(processesPage.saveButton).toBeDisabled();
  });
});

test('refuse a collection member the user lookup does not know', async ({
  page,
  collection,
  collectionPage,
}) => {
  await collectionPage.goto(collection);
  await collectionPage.openTab('Users');
  await page.getByRole('tabpanel').getByRole('button', {name: 'Add', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: 'Add user'});
  const search = dialog.getByRole('combobox', {name: /Users/});
  await Promise.all([
    page.waitForResponse(
      (response) =>
        response.url().includes('/api/identity/search') &&
        new URL(response.url()).searchParams.get('terms') === UNKNOWN_USER
    ),
    search.pressSequentially(UNKNOWN_USER),
  ]);
  await expect(page.getByRole('option')).toHaveCount(1);
  await page.getByRole('option').click();

  await expect(page.getByText(NOT_FOUND)).toBeVisible();
  await expect(dialog.getByRole('button', {name: 'Add', exact: true})).toBeDisabled();
});

test('refuse an alert recipient who is not a known user', async ({
  page,
  api,
  collection,
  collectionPage,
  uniqueName,
}) => {
  const reportName = uniqueName('Order count');
  await api.createReport(reportName, collection.id);

  await collectionPage.goto(collection);
  await collectionPage.openTab('Alerts');
  await page.getByRole('button', {name: 'Create new alert'}).click();
  const dialog = page.getByRole('dialog', {name: 'Create new alert'});
  await dialog.getByRole('textbox', {name: 'Alert name'}).fill(uniqueName('Too many orders'));
  await dialog.getByRole('combobox', {name: 'When report'}).click();
  await page.getByRole('option', {name: reportName}).click();
  await dialog.getByRole('textbox', {name: 'Value'}).fill('50');
  await dialog.getByRole('textbox', {name: 'Send email to'}).fill(UNKNOWN_EMAIL);
  await dialog.getByRole('textbox', {name: 'Send email to'}).press('Enter');
  await dialog.getByRole('button', {name: 'Create alert'}).click();

  await expect(
    page.getByText(
      `Users with the following email addresses are not available for receiving alerts: ${UNKNOWN_EMAIL}`
    )
  ).toBeVisible();
  await expect(dialog).toBeVisible();
});
