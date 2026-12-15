/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {expect} from '@playwright/test';
import {waitForAssertion} from 'utils/waitForAssertion';
import {test} from 'fixtures';
import {deploy, createInstances} from 'utils/zeebeClient';
import {navigateToApp} from '@pages/UtilitiesPage';
import {sleep} from 'utils/sleep';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {findUserTask, expectProcessState} from '@requestHelpers';
import {buildUrl, jsonHeaders} from 'utils/http';

let customHeadersProcessInstanceKey: string;

test.beforeAll(async () => {
  await deploy([
    './resources/usertask_to_be_completed.bpmn',
    './resources/user_task_with_form.bpmn',
    './resources/user_task_form.form',
    './resources/user_task_with_form_and_vars.bpmn',
    './resources/user_task_with_form_rerender_1.bpmn',
    './resources/user_task_with_form_rerender_2.bpmn',
    './resources/checkbox_task_with_form.bpmn',
    './resources/form_with_checkbox.form',
    './resources/checklist_task_with_form.bpmn',
    './resources/form_with_checklist.form',
    './resources/date_and_time_task_with_form.bpmn',
    './resources/form_with_date_and_time.form',
    './resources/number_task_with_form.bpmn',
    './resources/form_with_number.form',
    './resources/radio_button_task_with_form.bpmn',
    './resources/form_with_radio_button.form',
    './resources/select_task_with_form.bpmn',
    './resources/form_with_select.form',
    './resources/tag_list_task_with_form.bpmn',
    './resources/form_with_tag_list.form',
    './resources/text_templating_form_task.bpmn',
    './resources/form_with_text_templating.form',
    './resources/processWithDeployedForm.bpmn',
    './resources/create_invoice.form',
    './resources/zeebe_and_job_worker_process.bpmn',
    './resources/bigVariableProcessWithForm.bpmn',
    './resources/bigVariableForm.form',
    './resources/employee_registration_no_output_mapping.bpmn',
    './resources/employee_details_form.form',
    './resources/employee_confirmation_form.form',
    './resources/usertask_with_custom_headers.bpmn',
  ]);
  await sleep(1000);

  await Promise.all([
    createInstances('usertask_to_be_completed', 1, 1),
    createInstances('user_registration', 1, 3),
    createInstances('user_registration_with_vars', 1, 2, {
      name: 'Jane',
      age: '50',
    }),
    createInstances('user_task_with_form_rerender_1', 1, 1, {
      name: 'Mary',
      age: '20',
    }),
    createInstances('user_task_with_form_rerender_2', 1, 1, {
      name: 'Stuart',
      age: '30',
    }),
    createInstances('Checkbox_User_Task', 1, 1),
    createInstances('Checklist_Task', 1, 1),
    createInstances('Date_and_Time_Task', 1, 1),
    createInstances('Number_Task', 1, 2),
    createInstances('Tag_List_Task', 1, 1),
    createInstances('Radio_Button_User_Task', 1, 1),
    createInstances('Select', 1, 1),

    createInstances('Text_Templating_Form_Task', 1, 1, {
      name: 'Jane',
      age: '50',
    }),
    createInstances('processWithDeployedForm', 1, 1),
    createInstances('zeebe_and_job_worker_process', 1, 1),
    createInstances('bigVariableProcessWithForm', 1, 1),
    createInstances('employee_registration_no_output_mapping', 1, 1),
  ]);

  const [customHeadersInstance] = await createInstances(
    'usertask_with_custom_headers',
    1,
    1,
  );
  customHeadersProcessInstanceKey = String(
    customHeadersInstance.processInstanceKey,
  );

  await sleep(1000);
});

test.describe('task details page', () => {
  test.beforeEach(async ({page, loginPage}) => {
    await navigateToApp(page, 'tasklist');
    await loginPage.login('demo', 'demo');
    await expect(page).toHaveURL('/tasklist');
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test('load task details when a task is selected', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.openTask('usertask_to_be_completed');

    await expect(taskDetailsPage.detailsHeader).toBeVisible();
    await expect(taskDetailsPage.detailsHeader).toContainText(
      'Some user activity',
    );
    await expect(taskDetailsPage.detailsHeader).toContainText(
      'usertask_to_be_completed',
    );
    await expect(taskDetailsPage.detailsHeader).toContainText('Unassigned');
    await expect(taskDetailsPage.assignToMeButton).toBeVisible();

    await expect(taskDetailsPage.detailsPanel).toBeVisible();
    await expect(taskDetailsPage.detailsPanel).toContainText('Creation date');
    await expect(
      taskDetailsPage.detailsPanel.getByText(
        /^\d{2}\s\w{3}\s\d{4}\s-\s\d{1,2}:\d{2}\s(AM|PM)$/,
      ),
    ).toBeVisible();
    await expect(taskDetailsPage.detailsPanel).toContainText('Candidates');
    await expect(taskDetailsPage.detailsPanel).toContainText('No candidates');
    await expect(taskDetailsPage.detailsPanel).toContainText('Due date');
    await expect(taskDetailsPage.detailsPanel).toContainText('No due date');
    await expect(taskDetailsPage.detailsPanel).not.toContainText(
      'Completion date',
    );
  });

  test('assign and unassign task', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.openTask('usertask_to_be_completed');

    await expect(taskDetailsPage.assignToMeButton).toBeVisible({
      timeout: 60000,
    });
    await expect(taskDetailsPage.completeTaskButton).toBeDisabled();
    await taskDetailsPage.clickAssignToMeButton();

    await expect(taskDetailsPage.unassignButton).toBeVisible({timeout: 60000});
    await expect(taskDetailsPage.completeTaskButton).toBeEnabled();
    await expect(taskDetailsPage.assignee).toHaveText('Assigned to me', {
      useInnerText: true,
    });

    await taskDetailsPage.unassignButton.click();
    await expect(taskDetailsPage.assignToMeButton).toBeVisible();
    await expect(taskDetailsPage.completeTaskButton).toBeDisabled();
    await expect(taskDetailsPage.assignee).toHaveText('Unassigned', {
      useInnerText: true,
    });

    await page.reload();

    await expect(taskDetailsPage.completeTaskButton).toBeDisabled({
      timeout: 60000,
    });
  });

  test('complete task', async ({page, taskPanelPage, taskDetailsPage}) => {
    await taskPanelPage.openTask('usertask_to_be_completed');

    const taskUrl = page.url();
    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.completeTaskButton.click();
    await expect(taskDetailsPage.pickATaskHeader).toBeVisible();

    await page.goto(taskUrl);

    await expect(taskDetailsPage.assignToMeButton).toBeHidden();
    await expect(taskDetailsPage.unassignButton).toBeHidden();
    await expect(taskDetailsPage.completeTaskButton).toBeHidden();
  });

  test('complete zeebe and job worker tasks @v1-only', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    test.slow();
    await taskPanelPage.openTask('Zeebe_user_task');
    await taskDetailsPage.clickUnassignButton();
    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.completeTaskButton).toBeEnabled();
    await taskDetailsPage.addVariable({
      name: 'zeebeVar',
      value: '{"Name":"John","Age":20}',
    });
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.openTask('JobWorker_user_task');
    // After the Zeebe task is completed it drops out of the "All open tasks"
    // list, and the resulting reflow can deselect the just-clicked JobWorker
    // task — leaving the details panel on "Pick a task to work on" with a stale
    // (enabled) Complete Task button from the previous panel still mounted.
    // Re-open the task until its details actually load (Assign to me visible for
    // the unassigned task), then assert the Complete Task button is disabled.
    await waitForAssertion({
      assertion: async () => {
        await expect(taskDetailsPage.assignToMeButton).toBeVisible({
          timeout: 60000,
        });
        await expect(taskDetailsPage.completeTaskButton).toBeDisabled();
      },
      onFailure: async () => {
        await taskPanelPage.openTask('JobWorker_user_task');
      },
    });
    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.completeTaskButton).toBeEnabled();
    await taskDetailsPage.addVariable({
      name: 'jobWorkerVar',
      value: '{"Name":"John","Age":22}',
    });
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Zeebe_user_task');
    await waitForAssertion({
      assertion: async () => {
        await expect(page.getByRole('cell', {name: 'zeebeVar'})).toBeVisible({
          timeout: 60000,
        });
      },
      onFailure: async () => {
        await page.reload();
      },
    });
    await expect(taskDetailsPage.assignToMeButton).toBeHidden();
    await expect(taskDetailsPage.unassignButton).toBeHidden();
    await expect(taskDetailsPage.completeTaskButton).toBeHidden();

    await taskPanelPage.openTask('JobWorker_user_task');

    // this is necessary because sometimes the importer takes some time to receive the variables
    await waitForAssertion({
      assertion: async () => {
        await expect(
          page.getByRole('cell', {name: 'jobWorkerVar'}),
        ).toBeVisible();
        await expect(page.getByRole('cell', {name: 'zeebeVar'})).toBeVisible({
          timeout: 60000,
        });
      },
      onFailure: async () => {
        await page.reload();
      },
    });
    await expect(taskDetailsPage.assignToMeButton).toBeHidden();
    await expect(taskDetailsPage.unassignButton).toBeHidden();
    await expect(taskDetailsPage.completeTaskButton).toBeHidden();
  });

  test('task completion with form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.openTask('User registration');

    await expect(taskDetailsPage.nameInput).toBeVisible();
    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.unassignButton).toBeVisible();

    await taskDetailsPage.fillTextInput('Name*', 'Jon');
    await taskDetailsPage.fillTextInput('Address*', 'Earth');
    await taskDetailsPage.fillTextInput('Age', '21');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('User registration');

    await taskDetailsPage.assertFieldValue('Name*', 'Jon');
    await taskDetailsPage.assertFieldValue('Address*', 'Earth');
    await taskDetailsPage.assertFieldValue('Age', '21');
  });

  //Skipped due to bug 54020: https://github.com/camunda/camunda/issues/54020
  test.skip('task completion with deployed form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await expect(async () => {
      await expect(
        taskPanelPage.availableTasks
          .getByText('processWithDeployedForm')
          .first(),
      ).toBeVisible();
    }).toPass();
    await taskPanelPage.openTask('processWithDeployedForm');

    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.unassignButton).toBeVisible();
    await taskDetailsPage.fillTextInput('Client Name*', 'Jon');
    await taskDetailsPage.fillTextInput('Client Address*', 'Earth');
    await taskDetailsPage.fillDatetimeField('Invoice Date', '1/1/3000');
    await taskDetailsPage.fillDatetimeField('Due Date', '1/2/3000');
    await taskDetailsPage.fillTextInput('Invoice Number*', '123');

    await taskDetailsPage.selectDropdownOption(
      'USD - United States Dollar',
      'EUR - Euro',
    );

    await taskDetailsPage.addDynamicListRow();
    await taskDetailsPage.fillDynamicList('Item Name*', 'Laptop');
    await taskDetailsPage.fillDynamicList('Unit Price*', '1');
    await taskDetailsPage.fillDynamicList('Quantity*', '2');

    await expect(taskDetailsPage.form).toContainText('EUR 231');
    await expect(taskDetailsPage.form).toContainText('EUR 264');
    await expect(taskDetailsPage.form).toContainText('Total: EUR 544.5');

    await taskDetailsPage.completeTaskButton.click();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible({
      timeout: 60000,
    });

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await expect(async () => {
      await expect(
        taskPanelPage.availableTasks
          .getByText('processWithDeployedForm')
          .first(),
      ).toBeVisible();
    }).toPass();
    await taskPanelPage.openTask('processWithDeployedForm');

    await taskDetailsPage.assertFieldValue('Client Name*', 'Jon');
    await taskDetailsPage.assertFieldValue('Client Address*', 'Earth');
    await taskDetailsPage.assertFieldValue('Invoice Date*', '1/1/3000');
    await taskDetailsPage.assertFieldValue('Due Date*', '1/2/3000');
    await taskDetailsPage.assertFieldValue('Invoice Number*', '123');

    expect(await taskDetailsPage.getDynamicListValues('Item Name*')).toEqual([
      'Laptop1',
      'Laptop2',
    ]);

    expect(await taskDetailsPage.getDynamicListValues('Unit Price*')).toEqual([
      '11',
      '12',
    ]);

    expect(await taskDetailsPage.getDynamicListValues('Quantity*')).toEqual([
      '21',
      '22',
    ]);

    await expect(taskDetailsPage.form).toContainText('EUR 231');
    await expect(taskDetailsPage.form).toContainText('EUR 264');
    await expect(taskDetailsPage.form).toContainText('Total: EUR 544.5');
  });

  test('task completion with form from assigned to me filter', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.openTask('User registration');

    await expect(taskDetailsPage.nameInput).toBeVisible();
    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.completeTaskButton).toBeEnabled();

    await taskPanelPage.filterBy('Assigned to me');
    await taskPanelPage.openTask('User registration');

    await expect(taskDetailsPage.nameInput).toBeVisible();
    await taskDetailsPage.fillTextInput('Name*', 'Gaius Julius Caesar');
    await taskDetailsPage.fillTextInput('Address*', 'Rome');
    await taskDetailsPage.fillTextInput('Age', '55');

    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();

    // Multiple "User registration" tasks may be completed across tests in this
    // file. openTask clicks .nth(0), which can land on an earlier completion
    // (e.g. Jon/Earth from "task completion with form") before the indexer
    // surfaces the just-completed task at the top. Re-open and re-assert on
    // reload so we eventually inspect the right task.
    await waitForAssertion({
      assertion: async () => {
        await taskPanelPage.openTask('User registration');
        await taskDetailsPage.assertFieldValue('Name*', 'Gaius Julius Caesar');
        await taskDetailsPage.assertFieldValue('Address*', 'Rome');
        await taskDetailsPage.assertFieldValue('Age', '55');
      },
      onFailure: async () => {
        await page.reload();
        await taskPanelPage.filterBy('Completed');
        await taskPanelPage.assertCompletedHeadingVisible();
      },
    });
  });

  test('task completion with prefilled form', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('User registration with vars');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.assertFieldValue('Name*', 'Jane');
    await taskDetailsPage.assertFieldValue('Address*', '');
    await taskDetailsPage.assertFieldValue('Age', '50');

    await taskDetailsPage.fillTextInput('Name*', 'Jon');
    await taskDetailsPage.fillTextInput('Address*', 'Earth');
    await taskDetailsPage.fillTextInput('Age', '21');

    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();

    // The completed task can briefly show stale prefilled values before the
    // submitted variable values rehydrate into the form — same race seen on
    // the checklist form. Re-open and reassert on reload until the correct
    // submitted values appear.
    await waitForAssertion({
      assertion: async () => {
        await taskPanelPage.openTask('User registration with vars');
        await taskDetailsPage.assertFieldValue('Name*', 'Jon');
        await taskDetailsPage.assertFieldValue('Address*', 'Earth');
        await taskDetailsPage.assertFieldValue('Age', '21');
      },
      onFailure: async () => {
        await page.reload();
        await taskPanelPage.assertCompletedHeadingVisible();
      },
    });
  });

  // eslint-disable-next-line playwright/expect-expect
  test('should rerender forms properly', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.openTask('User Task with form rerender 1');
    await taskDetailsPage.assertFieldValue('Name*', 'Mary');

    await taskPanelPage.openTask('User Task with form rerender 2');
    await taskDetailsPage.assertFieldValue('Name*', 'Stuart');
  });

  test('variables are passed along the forms if no output variables are defined', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Employee Details');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.fillTextInput('Employee Name', 'Gaius Julius Caesar');
    await taskDetailsPage.fillTextInput('Department', 'Rome');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();
    // Wait for the completion toast to auto-dismiss before completing the
    // second task. taskCompletedBanner is an unscoped getByText('Task
    // completed') and the toasts stack, so a lingering first toast makes the
    // second assertion match two elements (strict-mode violation).
    await expect(taskDetailsPage.taskCompletedBanner).toBeHidden({
      timeout: 15000,
    });

    await taskPanelPage.filterBy('Unassigned');
    // The next task can take a moment to be indexed/rendered right after
    // the previous one completes, so allow more time than the default 10s
    // before handing off to openTask's own (shorter) click timeout.
    //
    // This spec runs under several Playwright projects (chromium/firefox/
    // msedge/tasklist-v1-e2e/tasklist-v2-e2e) against one shared cluster, and
    // each project's beforeAll seeds its own instance. Every run advances its
    // "Employee Details" task to "Confirm Employee Details", so more than one
    // such task can be present at once. Scope to .first() to avoid a
    // strict-mode violation; openTask already targets .nth(0) and every run
    // fills identical values, so any matching task is equivalent here.
    await expect(
      taskPanelPage.availableTasks
        .getByText('Confirm Employee Details', {
          exact: true,
        })
        .first(),
    ).toBeVisible({timeout: 30000});
    await taskPanelPage.openTask('Confirm Employee Details');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.assertFieldValue(
      'Employee Name',
      'Gaius Julius Caesar',
    );
    await taskDetailsPage.assertFieldValue('Department', 'Rome');

    await taskDetailsPage.checkChecklistBox('Confirm');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();
  });

  test('task completion with number form by input', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('UserTask_Number');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.fillTextInput('Number', '4');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('UserTask_Number');

    await taskDetailsPage.assertFieldValue('Number', '4');
  });

  test('task completion with number form by buttons', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('UserTask_Number');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.clickIncrementButton();
    await taskDetailsPage.assertFieldValue('Number', '1');
    await taskDetailsPage.clickIncrementButton();
    await taskDetailsPage.assertFieldValue('Number', '2');
    await taskDetailsPage.clickDecrementButton();
    await taskDetailsPage.assertFieldValue('Number', '1');
    await sleep(500);
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();

    // The sibling "by input" test completes another UserTask_Number instance
    // with value 4. openTask clicks .nth(0), which can land on that earlier
    // completion until this task's value-1 completion is indexed. Re-open and
    // reassert on reload so we eventually inspect the just-completed task.
    await waitForAssertion({
      assertion: async () => {
        await taskPanelPage.openTask('UserTask_Number');
        await taskDetailsPage.assertFieldValue('Number', '1');
      },
      onFailure: async () => {
        await page.reload();
        await taskPanelPage.assertCompletedHeadingVisible();
      },
    });
  });

  test('task completion with date and time form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Date and Time Task');
    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.fillDatetimeField('Date', '1/1/3000');
    await taskDetailsPage.fillDatetimeField('Time', '12:00 PM');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();
    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Date and Time Task');
    await taskDetailsPage.assertFieldValue('Date', '1/1/3000');
    await taskDetailsPage.assertFieldValue('Time', '12:00 PM');
  });

  test('task completion with checkbox form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Checkbox Task');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.checkCheckbox();
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Checkbox Task');

    await expect(taskDetailsPage.checkbox).toBeChecked();
  });

  test('task completion with select form', async ({
    page,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Select User Task');
    await taskDetailsPage.clickAssignToMeButton();

    await expect(taskDetailsPage.unassignButton).toBeVisible();
    await taskDetailsPage.selectDropdownValue('Value');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();

    // The reopened completed task can briefly render the select placeholder
    // before the submitted value rehydrates, so re-open and reassert on reload.
    await waitForAssertion({
      assertion: async () => {
        await taskPanelPage.openTask('Select User Task');
        await expect(taskDetailsPage.form).toContainText('Value');
      },
      onFailure: async () => {
        await page.reload();
        await taskPanelPage.assertCompletedHeadingVisible();
      },
    });
  });

  test('task completion with radio button form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Radio Button Task');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.clickRadioButton('Value');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Radio Button Task');

    await taskDetailsPage.assertItemChecked('Value');
  });

  test('task completion with checklist form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Checklist User Task');
    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.checkChecklistBox('Value1');
    await taskDetailsPage.checkChecklistBox('Value2');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Checklist User Task');

    await taskDetailsPage.assertItemChecked('Value1');
    await taskDetailsPage.assertItemChecked('Value2');
  });

  // Skipped due to bug #62713: https://github.com/camunda/camunda/issues/62713
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip('task completion with tag list form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    test.slow();
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Tag list Task');
    await taskDetailsPage.clickAssignToMeButton();

    await taskDetailsPage.selectTaglistValues(['Value 2', 'Value']);
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.assertCompletedHeadingVisible();
    await taskPanelPage.openTask('Tag list Task');

    await expect(
      taskDetailsPage.form.getByText('Value', {exact: true}),
    ).toBeVisible();
    await expect(taskDetailsPage.form.getByText('Value 2')).toBeVisible();
  });

  // Skipped due to bug #62713: https://github.com/camunda/camunda/issues/62713
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip('task completion with text template form', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    test.slow();
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Text_Templating_Form_Task');
    await taskDetailsPage.clickAssignToMeButton();

    await expect(taskDetailsPage.form).toContainText('Hello Jane');
    await expect(taskDetailsPage.form).toContainText('You are 50 years old');
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await taskPanelPage.filterBy('Completed');
    await taskPanelPage.openTask('Text_Templating_Form_Task');

    await expect(taskDetailsPage.form).toContainText('Hello Jane');
    await expect(taskDetailsPage.form).toContainText('You are 50 years old');
  });

  test('user task with custom headers can be completed and process continues', async ({
    request,
    taskPanelPage,
    taskDetailsPage,
  }) => {
    // Drive the flow against the exact instance this project seeded in
    // beforeAll. This spec runs under several Playwright projects against one
    // shared cluster, so searching /process-instances for an ACTIVE instance
    // could return one another project is concurrently assigning/completing,
    // making findUserTask's single-CREATED-task assertion race.
    const processInstanceKey = customHeadersProcessInstanceKey;

    const userTaskKey = await findUserTask(
      request,
      processInstanceKey,
      'CREATED',
    );

    const userTaskRes = await request.get(
      buildUrl(`/user-tasks/${userTaskKey}`),
      {headers: jsonHeaders()},
    );
    expect((await userTaskRes.json()).customHeaders).toEqual({
      TaskHeaderTest: 'TaskHeaderValue',
    });

    // Navigate straight to the task we tracked above by its key. Opening by
    // name would click .nth(0) among all the projects' identically-named
    // tasks and could complete a different instance than processInstanceKey,
    // making the final state assertion non-deterministic.
    await taskPanelPage.goToTaskDetails(userTaskKey);
    await taskDetailsPage.clickAssignToMeButton();
    await expect(taskDetailsPage.completeTaskButton).toBeEnabled();
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();

    await expectProcessState(request, processInstanceKey, 'COMPLETED');
  });

  test('show process model', async ({taskPanelPage, taskDetailsPage}) => {
    await taskPanelPage.openTask('User registration');

    await expect(taskDetailsPage.processTab).toBeVisible();
    await taskDetailsPage.processTab.click();

    await expect(taskDetailsPage.bpmnDiagram).toBeVisible();
  });

  test('task completion with large variable form @v1-only', async ({
    taskPanelPage,
    taskDetailsPage,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Big Variable Usertask');

    await taskDetailsPage.clickAssignToMeButton();
    await taskDetailsPage.assertFieldValue(
      'Process input variable',
      'name:"Adeel Solangi"',
      {contains: true},
    );
    await taskDetailsPage.assertFieldValue(
      'Process input variable',
      'Maecenas quis nisi nunc.", version:2.69',
      {contains: true},
    );
    await taskDetailsPage.clickCompleteTaskButton();
    await expect(taskDetailsPage.taskCompletedBanner).toBeVisible();
  });

  // Skipped due to bug #41614: https://github.com/camunda/camunda/issues/41614
  // eslint-disable-next-line playwright/no-skipped-test
  test.skip('task completion with large variable form @v2-only', async ({
    taskPanelPage,
    page,
  }) => {
    await taskPanelPage.filterBy('Unassigned');
    await taskPanelPage.openTask('Big Variable Usertask');

    await expect(page.getByText('Variables are too large')).toBeVisible();
  });
});
