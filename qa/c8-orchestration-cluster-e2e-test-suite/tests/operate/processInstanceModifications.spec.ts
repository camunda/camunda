/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {deploy, createSingleInstance} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToAppHome, hideHelperModals} from '@pages/UtilitiesPage';
import {waitForAssertion} from 'utils/waitForAssertion';
import {assertJsonEqual} from '../../utils/assertJsonEqual';
import {searchVariableByNameAndProcessInstanceKey} from 'utils/requestHelpers/variable-requestHelpers';

// Planned tree items are named "<element>, this element instance is planned to
// be added". Newer builds render the suffix as visually hidden text, which
// browsers join to the element name with a space before the comma.
const plannedTreeItemName = (elementName: string) =>
  new RegExp(
    `${elementName.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')}\\s?, this element instance is planned to be added`,
  );

type ProcessInstance = {
  processInstanceKey: string;
};

const activityNode = 'Node';
const activityFirstSubprocess = 'FirstSubprocess';
const activityCollectMoney = 'CollectMoney';
const validJSONValue1 = {
  employeeId: {
    value: 'E123',
    type: 'String',
  },
  employeeName: {
    value: 'Alice Smith',
    type: 'String',
  },
  employeeEmail: {
    value: 'alice@example.com',
    type: 'String',
  },
  employeeRole: {
    value: 'Developer',
    type: 'String',
  },
  documentsVerified: {
    value: true,
    type: 'Boolean',
  },
  startDate: {
    value: '2025-08-01',
    type: 'String',
  },
};
const validJSONValue2 = {
  employeeId: {
    value: 'E123',
    type: 'String',
  },
};

const neverFailsNode = 'neverFails';
const neverFailsHistoryItem = 'Never fails';
const endElement = 'end';

test.beforeAll(async () => {
  await deploy([
    './resources/withoutIncidentsProcess_v_1.bpmn',
    './resources/EmbeddedSubprocess.bpmn',
  ]);
});

test.describe('Process Instance Modifications', () => {
  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.describe('Edit variable modifications', () => {
    let instance: ProcessInstance;

    test.beforeEach(
      async ({
        page,
        request,
        operateHomePage,
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        instance = await createSingleInstance('withoutIncidentsProcess', 1, {
          test: 123,
          foo: 'bar',
        });
        await searchVariableByNameAndProcessInstanceKey(request, {
          processInstanceKey: instance.processInstanceKey,
          name: 'foo',
        });
        await navigateToAppHome(page, 'operate');
        await expect(operateHomePage.operateBanner).toBeVisible();
        await hideHelperModals(page);
        await operateProcessInstancePage.gotoProcessInstancePage({
          id: instance.processInstanceKey,
        });
        await expect(
          operateProcessInstancePage.getVariableTestId('foo'),
        ).toBeVisible();
        await operateProcessInstancePage.enterModificationMode();
        await expect(
          operateProcessInstancePage.modificationModeText,
        ).toBeVisible();
        await operateProcessInstanceViewModificationModePage.moveInstanceFromSelectedFlowNodeToTarget(
          neverFailsNode,
          endElement,
        );
        await operateProcessInstanceViewModificationModePage.verifyModificationOverlay(
          neverFailsNode,
          -1,
        );
        await operateProcessInstanceViewModificationModePage.verifyModificationOverlay(
          endElement,
          1,
        );
      },
    );

    test('Editing a variable creates a modification entry', async ({
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '1',
      );

      await expect(
        operateProcessInstanceViewModificationModePage.lastAddedModificationText,
      ).toBeVisible();
      await expect(
        operateProcessInstanceViewModificationModePage.getEditVariableModificationText(
          'foo',
        ),
      ).toBeVisible();
    });

    test('Editing the same variable twice shows the latest value', async ({
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '1',
      );
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '3',
      );
      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();

      await expect(
        operateProcessInstanceViewModificationModePage.getDialogVariableModificationSummaryText(
          'foo',
          '3',
        ),
      ).toBeVisible();
    });

    test('Undoing a variable edit reverts to the previous value', async ({
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '1',
      );
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '3',
      );
      await operateProcessInstanceViewModificationModePage.undoModification();
      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();

      await expect(
        operateProcessInstanceViewModificationModePage.getDialogVariableModificationSummaryText(
          'foo',
          '1',
        ),
      ).toBeVisible();
    });

    test('A variable edit can be removed from the Apply Modifications dialog', async ({
      operateProcessInstancePage,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.editVariableValue(
        'foo',
        '2',
      );
      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
      await expect(
        operateProcessInstanceViewModificationModePage.getVariableModificationSummaryText(
          'foo',
          '2',
        ),
      ).toBeVisible();
      await operateProcessInstanceViewModificationModePage.clickDeleteVariableModification();
      await operateProcessInstanceViewModificationModePage.clickCancel();

      await expect(
        operateProcessInstancePage
          .getVariableTestId('foo')
          .getByRole('group', {name: 'foo', exact: true}),
      ).toContainText('"bar"');
      await expect(
        operateProcessInstancePage
          .getVariableTestId('test')
          .getByRole('group', {name: 'test', exact: true}),
      ).toContainText('123');
    });
  });

  test.describe('Add variable modifications', () => {
    let instance: ProcessInstance;

    test.beforeEach(
      async ({
        page,
        request,
        operateHomePage,
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        instance = await createSingleInstance('withoutIncidentsProcess', 1, {
          test: 123,
          foo: 'bar',
        });
        await searchVariableByNameAndProcessInstanceKey(request, {
          processInstanceKey: instance.processInstanceKey,
          name: 'foo',
        });
        await navigateToAppHome(page, 'operate');
        await expect(operateHomePage.operateBanner).toBeVisible();
        await hideHelperModals(page);
        await operateProcessInstancePage.gotoProcessInstancePage({
          id: instance.processInstanceKey,
        });
        await expect(
          operateProcessInstancePage.getVariableTestId('foo'),
        ).toBeVisible();
        await operateProcessInstancePage.enterModificationMode();
        await expect(
          operateProcessInstancePage.modificationModeText,
        ).toBeVisible();
        await operateProcessInstanceViewModificationModePage.addTokenToFlowNode(
          neverFailsNode,
        );
        await operateProcessInstanceViewModificationModePage.verifyModificationOverlay(
          neverFailsNode,
          1,
        );
      },
    );

    test('Adding a new variable creates a modification entry', async ({
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test2',
        '1',
      );

      await expect(
        operateProcessInstanceViewModificationModePage.lastAddedModificationText,
      ).toBeVisible();
      await expect(
        operateProcessInstanceViewModificationModePage.getAddVariableModificationText(
          'test2',
        ),
      ).toBeVisible();
    });

    test('Editing an added variable name updates the modification entry', async ({
      page,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test2',
        '1',
      );
      await operateProcessInstanceViewModificationModePage
        .getNewVariableNameFieldSelector('0')
        .clear();
      await operateProcessInstanceViewModificationModePage
        .getNewVariableNameFieldSelector('0')
        .type('test2-edited');
      await page.keyboard.press('Tab');

      await expect(
        operateProcessInstanceViewModificationModePage.lastAddedModificationText,
      ).toBeVisible();
      await expect(
        operateProcessInstanceViewModificationModePage.getAddVariableModificationText(
          'test2-edited',
        ),
      ).toBeVisible();
      await expect(
        operateProcessInstanceViewModificationModePage.getNewVariableNameFieldSelector(
          '0',
        ),
      ).toHaveValue('test2-edited');
    });

    test('Undoing a variable name edit reverts to the original name', async ({
      page,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test2',
        '1',
      );
      await operateProcessInstanceViewModificationModePage
        .getNewVariableNameFieldSelector('0')
        .clear();
      await operateProcessInstanceViewModificationModePage
        .getNewVariableNameFieldSelector('0')
        .type('test2-edited');
      await page.keyboard.press('Tab');
      await operateProcessInstanceViewModificationModePage.undoModification();

      await expect(
        operateProcessInstanceViewModificationModePage.getNewVariableNameFieldSelector(
          '0',
        ),
      ).toHaveValue('test2');
    });

    test('Variables with the same name in different scopes are tracked as separate modifications', async ({
      operateProcessInstancePage,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test3',
        '1',
      );
      const addedTokenInHistory = plannedTreeItemName(neverFailsHistoryItem);
      await operateProcessInstancePage.clickTreeItem(addedTokenInHistory);
      await expect(
        operateProcessInstanceViewModificationModePage.noVariablesText,
      ).toBeVisible();

      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test3',
        '1',
      );

      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
      await expect(
        operateProcessInstanceViewModificationModePage.getDialogVariableModificationSummaryText(
          'test3',
          '1',
        ),
      ).toHaveCount(2);
      await operateProcessInstanceViewModificationModePage.clickDialogCancel();
    });

    test('A variable modification from a specific scope can be removed from the Apply Modifications dialog', async ({
      operateProcessInstancePage,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test3',
        '1',
      );
      const addedTokenInHistory = plannedTreeItemName(neverFailsHistoryItem);
      await operateProcessInstancePage.clickTreeItem(addedTokenInHistory);
      await expect(
        operateProcessInstanceViewModificationModePage.noVariablesText,
      ).toBeVisible({timeout: 30000});

      await operateProcessInstanceViewModificationModePage.addNewVariable(
        '0',
        'test3',
        '1',
      );

      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
      await operateProcessInstanceViewModificationModePage.deleteVariableModificationFromDialog(
        {nameText: 'test3: 1', scopeText: 'Never fails'},
      );
      await operateProcessInstanceViewModificationModePage.clickDialogCancel();

      await expect(
        operateProcessInstancePage.getVariableTestId('newVariables[0]'),
      ).toBeHidden({timeout: 30000});

      await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
      const row =
        operateProcessInstanceViewModificationModePage.applyModificationDialogVariableModificationRowByIndex(
          0,
        );
      await expect(row.nameValue).toHaveText('test3: 1');
      await expect(row.scope).toHaveText('Without Incidents Process');
    });
  });

  test.describe('Variables functionality in modification mode', () => {
    let instance: ProcessInstance;

    test.beforeEach(
      async ({page, request, operateHomePage, operateProcessInstancePage}) => {
        instance = await createSingleInstance('Process_EmbeddedSubprocess', 1, {
          meow: 0,
          testVariableNumber: 123,
          testVariableString: 'bar',
        });
        await searchVariableByNameAndProcessInstanceKey(request, {
          processInstanceKey: instance.processInstanceKey,
          name: 'testVariableString',
        });
        await navigateToAppHome(page, 'operate');
        await expect(operateHomePage.operateBanner).toBeVisible();
        await hideHelperModals(page);
        await operateProcessInstancePage.gotoProcessInstancePage({
          id: instance.processInstanceKey,
        });
        await expect(
          operateProcessInstancePage.getVariableTestId('testVariableString'),
        ).toBeVisible();
      },
    );

    test('Variables are not editable when entering modification mode', async ({
      operateProcessInstancePage,
    }) => {
      await operateProcessInstancePage.enterModificationMode();

      await expect(operateProcessInstancePage.addVariableButton).toBeHidden();
      await expect(
        operateProcessInstancePage.existingVariableByName('testVariableString')
          .editVariableModal.button,
      ).toBeHidden();
    });

    test('Unselected flow node has no add variable button in modification mode', async ({
      operateProcessInstancePage,
      operateProcessInstanceViewModificationModePage,
    }) => {
      await operateProcessInstancePage.enterModificationMode();
      await operateProcessInstanceViewModificationModePage.clickFlowNode(
        activityNode,
      );

      await expect(operateProcessInstancePage.addVariableButton).toBeHidden();
    });

    test.describe('after adding a token to CollectMoney', () => {
      test.beforeEach(
        async ({
          page,
          operateProcessInstancePage,
          operateProcessInstanceViewModificationModePage,
        }) => {
          // Entering modification mode and adding a token renders extra diagram
          // overlays; under memory pressure the renderer can crash mid-click
          // ("Target crashed"). Reloading relaunches the renderer and discards
          // the unsaved modification, so retry the whole enter-mode + add-token
          // flow on a fresh page.
          await waitForAssertion({
            assertion: async () => {
              await operateProcessInstancePage.enterModificationMode();
              await operateProcessInstanceViewModificationModePage.addTokenToFlowNode(
                activityCollectMoney,
              );
              await operateProcessInstanceViewModificationModePage.verifyModificationOverlay(
                activityCollectMoney,
                1,
              );
            },
            onFailure: async () => {
              await page.reload();
            },
          });
        },
      );

      test('Variables become editable after adding a token', async ({
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        await expect(
          operateProcessInstancePage.addVariableButton,
        ).toBeVisible();
        await expect(
          operateProcessInstanceViewModificationModePage.getEditVariableFieldSelector(
            'testVariableString',
          ),
        ).toBeEnabled();
        await expect(
          operateProcessInstanceViewModificationModePage.getEditVariableFieldSelector(
            'testVariableNumber',
          ),
        ).toBeEnabled();
      });

      test('Editing a variable and undoing restores original value', async ({
        operateProcessInstanceViewModificationModePage,
      }) => {
        await operateProcessInstanceViewModificationModePage.editVariableValue(
          'testVariableNumber',
          '1',
        );
        await expect(
          operateProcessInstanceViewModificationModePage.lastAddedModificationText,
        ).toBeVisible();
        await expect(
          operateProcessInstanceViewModificationModePage.getEditVariableModificationText(
            'testVariableNumber',
          ),
        ).toBeVisible();

        await operateProcessInstanceViewModificationModePage.undoModification();
        await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();

        await expect(
          operateProcessInstanceViewModificationModePage.getDialogVariableModificationSummaryText(
            'testVariableNumber',
            '1',
          ),
        ).toBeHidden();
      });

      test('Adding a duplicate variable name shows a validation error', async ({
        operateProcessInstanceViewModificationModePage,
      }) => {
        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testVariableNumber',
          '7',
        );
        await operateProcessInstanceViewModificationModePage.checkNewVariableErrorMessageText(
          0,
          'Name should be unique',
          'name',
        );
        await expect(
          operateProcessInstanceViewModificationModePage.newVariableByIndex(0)
            .nameErrorMessage!,
        ).toBeVisible();
      });

      test('Adding a variable with an empty name shows a validation error', async ({
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        const newNestedParentName = plannedTreeItemName(
          activityFirstSubprocess,
        );
        await operateProcessInstancePage.expandTreeItemInHistory(
          newNestedParentName,
        );
        const addedTokenInHistory = plannedTreeItemName(activityCollectMoney);
        await operateProcessInstancePage.clickTreeItem(addedTokenInHistory);

        await expect(
          operateProcessInstanceViewModificationModePage.noVariablesText,
        ).toBeVisible();
        await expect(
          operateProcessInstancePage.addVariableButton,
        ).toBeVisible();

        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          '',
          '"addedValue"',
        );
        await operateProcessInstanceViewModificationModePage.checkNewVariableErrorMessageText(
          0,
          'Name has to be filled',
          'name',
        );
      });

      test('JSON editor updates variable value correctly', async ({
        page,
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        const newNestedParentName = plannedTreeItemName(
          activityFirstSubprocess,
        );
        await operateProcessInstancePage.expandTreeItemInHistory(
          newNestedParentName,
        );
        const addedTokenInHistory = plannedTreeItemName(activityCollectMoney);
        await operateProcessInstancePage.clickTreeItem(addedTokenInHistory);

        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testEmptyVariable',
          '',
        );
        await operateProcessInstanceViewModificationModePage.checkNewVariableErrorMessageText(
          0,
          'Value has to be filled',
          'value',
        );

        await operateProcessInstanceViewModificationModePage
          .newVariableByIndex(0)
          .readModeValue.focus();
        await page.keyboard.insertText('meow');
        await operateProcessInstanceViewModificationModePage.checkNewVariableErrorMessageText(
          0,
          'Value has to be JSON',
          'value',
        );

        await operateProcessInstanceViewModificationModePage.editNewVariableJSONInModal(
          0,
          JSON.stringify(validJSONValue1),
        );

        await expect(
          operateProcessInstanceViewModificationModePage.lastAddedModificationText,
        ).toBeVisible();
        await expect(
          operateProcessInstanceViewModificationModePage.getAddVariableModificationText(
            'testEmptyVariable',
          ),
        ).toBeVisible();

        await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
        const summary =
          operateProcessInstanceViewModificationModePage.modalDialog.getByText(
            /^testEmptyVariable: /,
          );
        await expect(summary).toBeVisible();
        expect(
          JSON.parse(
            (await summary.innerText()).replace(/^testEmptyVariable: /, ''),
          ),
        ).toEqual(validJSONValue1);
      });

      test('New variable can be deleted via trash icon before applying', async ({
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        await operateProcessInstancePage.navigateToRootScope();
        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testVariableToRemove',
          '"to be removed"',
        );
        await operateProcessInstanceViewModificationModePage
          .newVariableByIndex(0)
          .deleteButton.click();

        await expect(
          operateProcessInstancePage.getVariableTestId('newVariables[0]'),
        ).toBeHidden();

        await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
        await operateProcessInstanceViewModificationModePage.expectVariableNotPresentInDialog(
          'testVariableToRemove',
        );
        await operateProcessInstanceViewModificationModePage.clickCancelButtonDialog();
      });

      test('New variable can be removed from the Apply Modifications dialog', async ({
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        await operateProcessInstancePage.navigateToRootScope();
        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testVariableToMeow',
          '"meow"',
        );

        await expect(
          operateProcessInstanceViewModificationModePage.lastAddedModificationText,
        ).toBeVisible();
        await expect(
          operateProcessInstanceViewModificationModePage.getAddVariableModificationText(
            'testVariableToMeow',
          ),
        ).toBeVisible();

        await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
        await operateProcessInstanceViewModificationModePage.deleteVariableModificationFromDialog(
          {nameText: 'testVariableToMeow: "meow"'},
        );
        await operateProcessInstanceViewModificationModePage.expectVariableNotPresentInDialog(
          'testVariableToMeow',
        );
        await operateProcessInstanceViewModificationModePage.clickCancelButtonDialog();
      });

      test('Applied modifications persist after reloading', async ({
        page,
        operateProcessInstancePage,
        operateProcessInstanceViewModificationModePage,
      }) => {
        const newNestedParentName = plannedTreeItemName(
          activityFirstSubprocess,
        );
        await operateProcessInstancePage.expandTreeItemInHistory(
          newNestedParentName,
        );
        const addedTokenInHistory = plannedTreeItemName(activityCollectMoney);
        await operateProcessInstancePage.clickTreeItem(addedTokenInHistory);

        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testLocalVariable',
          '"addedValue"',
        );

        await operateProcessInstancePage.navigateToRootScope();
        await operateProcessInstanceViewModificationModePage.addNewVariable(
          '0',
          'testNewMeowVariable',
          '7',
        );
        await operateProcessInstanceViewModificationModePage.editExistingVariableJSONInModal(
          'testVariableString',
          JSON.stringify(validJSONValue2),
        );

        await expect(
          operateProcessInstanceViewModificationModePage.lastAddedModificationText,
        ).toBeVisible();

        await operateProcessInstanceViewModificationModePage.clickReviewModificationsButton();
        await operateProcessInstanceViewModificationModePage.clickApplyButtonModificationsDialog();

        await expect(
          operateProcessInstanceViewModificationModePage.modificationModeText,
        ).toBeHidden();

        await waitForAssertion({
          assertion: async () => {
            await operateProcessInstancePage.expandTreeItemInHistory(
              activityFirstSubprocess,
            );
            await operateProcessInstancePage.clickInstanceHistoryElement(
              activityCollectMoney,
            );
            // Selecting a flow node (and reloading in onFailure) resets the
            // bottom panel to the Details tab, so the variables list is not
            // rendered until the Variables tab is (re)selected.
            await operateProcessInstancePage.clickVariablesTab();
            await expect(
              operateProcessInstancePage.existingVariableByName(
                'testLocalVariable',
              ).name,
            ).toBeVisible();
            expect(
              await operateProcessInstancePage
                .existingVariableByName('testLocalVariable')
                .value.innerText(),
            ).toContain('"addedValue"');

            await operateProcessInstancePage.navigateToRootScope();
            await operateProcessInstancePage.clickVariablesTab();
            await expect(
              operateProcessInstancePage.existingVariableByName(
                'testNewMeowVariable',
              ).name,
            ).toBeVisible();
            expect(
              await operateProcessInstancePage
                .existingVariableByName('testNewMeowVariable')
                .value.innerText(),
            ).toContain('7');
            await assertJsonEqual(
              operateProcessInstancePage.existingVariableByName(
                'testVariableString',
              ).value,
              validJSONValue2,
            );
          },
          onFailure: async () => {
            await page.reload();
            await hideHelperModals(page);
          },
        });
      });
    });
  });
});
