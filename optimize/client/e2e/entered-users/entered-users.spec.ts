/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

// Process owners, collection members and alert recipients when Optimize runs without Management
// Identity (optimize.security.management-identity.enabled=false): there is no user lookup, so a
// user is what was typed in. The counterpart with the lookup is tests/user-lookup.spec.ts
// (camunda/camunda#72056).

import {expect, test} from '../fixtures';
import {ORDER_PROCESS} from '../seed/dataset';

const TYPED_OWNER = 'grace@example.com';
const TYPED_RECIPIENT = 'stranger@example.com';

test.describe('process owner', () => {
  test.afterEach(async ({api}) => {
    await api.setProcessOwner(ORDER_PROCESS.key, null);
  });

  test('accept a typed owner', async ({processesPage}) => {
    await processesPage.goto();
    await processesPage.configure(ORDER_PROCESS.name);
    await processesPage.searchOwner(TYPED_OWNER);
    await processesPage.typedText(TYPED_OWNER).click();
    await processesPage.saveButton.click();

    await expect(processesPage.configureDialog).toBeHidden();
    await expect(processesPage.list.row(ORDER_PROCESS.name)).toContainText(TYPED_OWNER);
  });
});

test('give a user whose id was typed access to a collection', async ({
  page,
  johnPage,
  collection,
  collectionPage,
}) => {
  const john = await johnPage.request.get('/api/identity/current/user');
  const {id: johnId} = (await john.json()) as {id: string};

  await collectionPage.goto(collection);
  await collectionPage.openTab('Users');
  await page.getByRole('tabpanel').getByRole('button', {name: 'Add', exact: true}).click();
  const dialog = page.getByRole('dialog', {name: 'Add user'});
  const search = dialog.getByRole('combobox', {name: /Users/});
  // The options are rendered again when the search for the full text answers.
  await Promise.all([
    page.waitForResponse(
      (response) =>
        response.url().includes('/api/identity/search') &&
        new URL(response.url()).searchParams.get('terms') === johnId
    ),
    search.pressSequentially(johnId),
  ]);
  await page.getByRole('option', {name: johnId}).click();
  await expect(search).toHaveAccessibleName(/Total items selected: 1/);
  await dialog.getByRole('button', {name: 'Add', exact: true}).click();

  await expect(dialog).toBeHidden();
  await expect(page.getByRole('row', {name: new RegExp(johnId)})).toContainText('Viewer');

  await johnPage.goto(collection.url);
  await expect(johnPage.getByRole('heading', {name: collection.name})).toBeVisible();
});

test('accept an alert recipient as typed', async ({
  page,
  api,
  collection,
  collectionPage,
  uniqueName,
}) => {
  const reportName = uniqueName('Order count');
  const alertName = uniqueName('Too many orders');
  await api.createReport(reportName, collection.id);

  await collectionPage.goto(collection);
  await collectionPage.openTab('Alerts');
  await page.getByRole('button', {name: 'Create new alert'}).click();
  const dialog = page.getByRole('dialog', {name: 'Create new alert'});
  await dialog.getByRole('textbox', {name: 'Alert name'}).fill(alertName);
  await dialog.getByRole('combobox', {name: 'When report'}).click();
  await page.getByRole('option', {name: reportName}).click();
  await dialog.getByRole('textbox', {name: 'Value'}).fill('50');
  await dialog.getByRole('textbox', {name: 'Send email to'}).fill(TYPED_RECIPIENT);
  await dialog.getByRole('textbox', {name: 'Send email to'}).press('Enter');
  await dialog.getByRole('button', {name: 'Create alert'}).click();

  await expect(dialog).toBeHidden();
  await expect(page.getByRole('row', {name: new RegExp(alertName)})).toContainText(TYPED_RECIPIENT);
});
