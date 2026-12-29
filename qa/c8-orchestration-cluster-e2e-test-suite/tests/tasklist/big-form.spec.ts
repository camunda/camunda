/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from '@fixtures';
import {expect} from '@playwright/test';
import {navigateToApp} from '@pages/UtilitiesPage';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {expectVariableValues, startBigFormTask} from '@requestHelpers';
import {LOGIN_CREDENTIALS} from 'utils/constants';
import {cancelProcessInstance} from 'utils/zeebeClient';

const instancesToCancel: string[] = [];

const submittedValues = {
  text: ['Order TEST-1001', 'Prepared for Test Customer'],
  textboxes: {
    'Customer name': 'Test Customer',
    Comments: 'First line\nSecond line',
    Quantity: '42',
    'Delivery date': '1/15/3000',
    'Delivery time': '12:30 PM',
    Country: 'Portugal',
  },
  checkboxes: {
    'Gift wrap': true,
    Insurance: true,
    Tracking: false,
    Signature: true,
  },
  radios: {'Standard shipping': false, 'Express shipping': true},
  tagLists: {'Order labels': ['Fragile', 'Urgent']},
};

test.describe('Tasklist - Big form', () => {
  test.beforeEach(async ({page, loginPage}) => {
    await navigateToApp(page, 'tasklist');
    await loginPage.login(
      LOGIN_CREDENTIALS.username,
      LOGIN_CREDENTIALS.password,
    );
    await expect(page).toHaveURL('/tasklist');
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async () => {
    await Promise.all(
      instancesToCancel.map((key) => cancelProcessInstance(key)),
    );
    instancesToCancel.length = 0;
  });

  test('should save the value of every form component when the task is completed', async ({
    request,
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    const {processInstanceKey, userTaskKey} = await startBigFormTask(
      request,
      instancesToCancel,
      {orderNumber: 'TEST-1001'},
    );

    await test.step('Open the task and assign it', async () => {
      await taskPanelPage.taskLinkByKey(userTaskKey).click({timeout: 60_000});
      await taskDetailsPage.clickAssignToMeButton();
      await expect(taskDetailsPage.completeTaskButton).toBeEnabled();
    });

    await test.step('Fill in every component', async () => {
      await taskDetailsPage.fillTextInput('Customer name', 'Test Customer');
      await taskDetailsPage.fillTextInput(
        'Comments',
        'First line\nSecond line',
      );
      await taskDetailsPage.fillTextInput('Quantity', '42');
      await taskDetailsPage.fillDatetimeField('Delivery date', '1/15/3000');
      await taskDetailsPage.fillDatetimeField('Delivery time', '12:30 PM');
      await taskDetailsPage.checkChecklistBox('Gift wrap');
      await taskDetailsPage.selectFormOption('Country', 'Portugal');
      await taskDetailsPage.clickRadioButton('Express shipping');
      await taskDetailsPage.checkChecklistBox('Insurance');
      await taskDetailsPage.checkChecklistBox('Signature');
      await taskDetailsPage.selectFormTags('Order labels', [
        'Fragile',
        'Urgent',
      ]);
    });

    await test.step('Check that every component kept its value', async () => {
      await taskDetailsPage.assertFormValues(submittedValues);
    });

    await test.step('Complete the task', async () => {
      await taskDetailsPage.clickCompleteTaskButton();
      await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();
      await expectVariableValues(request, processInstanceKey, {
        customerName: 'Test Customer',
        comments: 'First line\nSecond line',
        quantity: 42,
        deliveryAt: '3000-01-15T12:30',
        giftWrap: true,
        country: 'pt',
        shippingMethod: 'express',
        extras: ['insurance', 'signature'],
        orderLabels: ['fragile', 'urgent'],
      });
    });

    await test.step('Reopen the completed task', async () => {
      await taskPanelPage.filterBy('Completed');
      await taskPanelPage.assertCompletedHeadingVisible();
      await taskPanelPage.taskLinkByKey(userTaskKey).click({timeout: 60_000});
      await expect(page).toHaveURL(new RegExp(`/tasklist/${userTaskKey}`));
      // The reload makes the form show the stored values, not cached ones.
      await page.reload();
      await expect(taskDetailsPage.form).toBeVisible();
      await expect(taskDetailsPage.completeTaskButton).toBeHidden();
    });

    await test.step('Check the submitted value of every component', async () => {
      await taskDetailsPage.assertFormValues(submittedValues);
    });
  });
});
