/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test} from 'fixtures';
import {expect} from '@playwright/test';
import {
  deploy,
  createInstances,
  cancelProcessInstance,
} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToAppHome} from '@pages/UtilitiesPage';
import {sleep} from 'utils/sleep';
import {waitForAssertion} from 'utils/waitForAssertion';
import {
  CreateProcessInstanceResponse,
  DeployResourceResponse,
} from '@camunda8/sdk/dist/c8/lib/C8Dto';
import {
  createInstanceOnceDeployed,
  deployUserTaskProcess,
  expectProcessDefinitionStateByKey,
  expectProcessInstanceCount,
  suspendDefinitionAndWait,
} from '@requestHelpers';
import {uniquePrefixedId} from 'utils/constants';

const PROCESS_INSTANCE_COUNT = 10;
const AUTO_MIGRATION_INSTANCE_COUNT = 6;
const MANUAL_MIGRATION_INSTANCE_COUNT = 3;

type ProcessDeployment = {
  readonly bpmnProcessId: string;
  readonly version: number;
};

type TestProcesses = {
  readonly processV1: ProcessDeployment;
  readonly processV2: ProcessDeployment;
  readonly processV3: ProcessDeployment;
};

let testProcesses: TestProcesses;
let processes: CreateProcessInstanceResponse[][] = [];

test.describe.serial('Process Instance Migration', () => {
  test.beforeAll(async () => {
    await deploy(['./resources/orderProcessMigration_v_1.bpmn']);
    const processV1: ProcessDeployment = {
      bpmnProcessId: 'orderProcessMigration',
      version: 1,
    };

    processes = await Promise.all(
      [...new Array(PROCESS_INSTANCE_COUNT)].map((_, index) =>
        createInstances(processV1.bpmnProcessId, processV1.version, 1, {
          key1: 'myFirstCorrelationKey',
          key2: 'mySecondCorrelationKey',
          key3: `myCorrelationKey${index}`,
        }),
      ),
    );

    const newProcessMigrationV2: DeployResourceResponse = await deploy([
      './resources/orderProcessMigration_v_2.bpmn',
    ]);
    const processV2: ProcessDeployment = {
      bpmnProcessId: 'orderProcessMigration',
      version: newProcessMigrationV2.processes[0].processDefinitionVersion,
    };
    const newProcessMigrationV3: DeployResourceResponse = await deploy([
      './resources/orderProcessMigration_v_3.bpmn',
    ]);
    expect(processV2.version).toBeGreaterThan(processV1.version);

    const processV3: ProcessDeployment = {
      bpmnProcessId: 'newOrderProcessMigration',
      version: newProcessMigrationV3.processes[0].processDefinitionVersion,
    };

    testProcesses = {
      processV1,
      processV2,
      processV3,
    };
    await sleep(2000);
  });

  test.beforeEach(async ({page, operateHomePage}) => {
    await navigateToAppHome(page, 'operate');
    await expect(operateHomePage.operateBanner).toBeVisible();
    await operateHomePage.clickProcessesTab();
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async () => {
    for (const process of processes) {
      for (const instance of process) {
        await cancelProcessInstance(instance.processInstanceKey as string);
      }
    }
  });

  test('Auto mapping migration', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateProcessMigrationModePage,
  }) => {
    test.slow();
    const sourceVersion = testProcesses.processV1.version.toString();
    const sourceBpmnProcessId = testProcesses.processV1.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;

    await test.step('Filter by process name and version', async () => {
      await operateFiltersPanelPage.selectProcess(sourceBpmnProcessId);

      // Wait for the process to be selected and version dropdown to be populated
      await sleep(1000);

      await operateFiltersPanelPage.selectVersion(sourceVersion);

      await expect
        .poll(() => operateFiltersPanelPage.processVersionFilter.innerText())
        .toBe(sourceVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    await test.step('Select first 6 process instances for migration', async () => {
      // Batch selection is disabled while the "Suspended" state filter is
      // active (the default processes view). Turn it off so the row-selection
      // checkboxes render.
      await operateFiltersPanelPage.clickSuspendedInstancesCheckbox();

      await operateProcessesPage.selectProcessInstances(
        AUTO_MIGRATION_INSTANCE_COUNT,
      );

      await operateProcessesPage.startMigration();
    });

    await test.step('Verify target process is preselected with auto-mapping and Complete Migration', async () => {
      await expect(
        operateProcessMigrationModePage.targetProcessCombobox,
      ).toHaveText(targetBpmnProcessId);

      await expect(
        operateProcessMigrationModePage.targetVersionDropdown,
      ).toHaveText(targetVersion, {
        useInnerText: true,
      });

      await operateProcessMigrationModePage.verifyFlowNodeMappings([
        {
          label: 'target element for check payment',
          targetName: 'Check payment',
        },
        {
          label: 'target element for ship articles',
          targetName: 'Ship Articles',
        },
        {
          label: 'target element for request for payment',
          targetName: 'Request for payment',
        },
        {label: 'target element for task a', targetName: 'Task A'},
        {label: 'target element for task b', targetName: 'Task B'},
        {label: 'target element for task c', targetName: 'Task C'},
        {label: 'target element for task d', targetName: 'Task D'},
        {
          label: 'target element for message interrupting',
          targetName: 'Message interrupting',
        },
        {
          label: 'target element for timer interrupting',
          targetName: 'Timer interrupting',
        },
        {
          label: 'target element for message non-interrupting',
          targetName: 'Message non-interrupting',
        },
        {
          label: 'target element for timer non-interrupting',
          targetName: 'Timer non-interrupting',
        },
        {
          label: /target element for message intermediate catch$/i,
          targetName: 'Message intermediate catch',
        },
        {
          label: /target element for timer intermediate catch$/i,
          targetName: 'Timer intermediate catch',
        },
        {
          label: 'target element for message event sub process',
          targetName: 'Message event sub process',
        },
        {
          label: 'target element for timer event sub process',
          targetName: 'Timer event sub process',
        },
        {label: 'target element for task e', targetName: 'Task E'},
        {label: 'target element for task f', targetName: 'Task F'},
        {
          label: 'target element for message receive task',
          targetName: 'Message receive task',
        },
        {
          label: 'target element for business rule task',
          targetName: 'Business rule task',
        },
        {label: 'target element for script task', targetName: 'Script task'},
        {label: 'target element for send task', targetName: 'Send Task'},
        {
          label: 'target element for timer start event',
          targetName: 'Timer start event',
        },
        {
          label: 'target element for signal start event',
          targetName: 'Signal start event',
        },
        {
          label: 'target element for signal boundary event',
          targetName: 'Signal boundary event',
        },
        {
          label: 'target element for signal intermediate catch',
          targetName: 'Signal intermediate catch',
        },
        {
          label: 'target element for signal event sub process',
          targetName: 'Signal event sub process',
        },
        {
          label: 'target element for error event sub process',
          targetName: 'Error event sub process',
        },
        {
          label: 'target element for error start event',
          targetName: 'Error start event',
        },
        {label: 'target element for task g', targetName: 'Task G'},
        {label: 'target element for sub process', targetName: 'Sub process'},
        {
          label: 'target element for multi instance sub process',
          targetName: 'Multi instance sub process',
        },
        {
          label: 'target element for multi instance task',
          targetName: 'Multi instance task',
        },
        {
          label: 'target element for compensation task',
          targetName: 'Compensation task',
        },
        {
          label: 'target element for compensation boundary event',
          targetName: 'Compensation boundary event',
        },
        {
          label: 'target element for message start event',
          targetName: 'Message start event',
        },
        {
          label: 'target element for ad hoc sub process',
          targetName: 'Ad hoc sub process',
        },
        {label: 'target element for task i', targetName: 'Task I'},
        {
          label:
            'target element for parallel multi instance ad hoc sub process',
          targetName: 'Parallel multi instance Ad hoc sub process',
        },
        {label: 'target element for task j', targetName: 'Task J'},
        {
          label:
            'target element for sequential multi instance ad hoc sub process',
          targetName: 'Sequential multi instance Ad hoc sub process',
        },
        {label: 'target element for task k', targetName: 'Task K'},
        {
          label: 'target element for ai agent task',
          targetName: 'AI agent Task',
        },
        {
          label: 'target element for agent tools',
          targetName: 'Agent tools',
        },
        {
          label: 'target element for ai agent sub process',
          targetName: 'AI Agent sub process',
        },
      ]);

      await operateProcessMigrationModePage.completeProcessInstanceMigration();

      await sleep(500);
    });

    await test.step('Verify 6 instances migrated to target version', async () => {
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await waitForAssertion({
        assertion: async () => {
          await expect(page.getByText(/\b6 results\b/)).toBeVisible({
            timeout: 3000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });

      await expect(
        operateProcessesPage.versionCells(targetVersion),
      ).toHaveCount(6, {
        timeout: 30000,
      });
    });
  });

  test('Migrated event sub processes', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();

    await test.step('Navigate to processes page', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    await test.step('Verify TaskF instances', async () => {
      await page.goto(
        `operate/processes?active=true&incidents=true&processDefinitionId=${targetBpmnProcessId}&processDefinitionVersion=${targetVersion}&elementId=TaskF`,
      );

      await expect(page.getByText(/\b6 results\b/)).toBeVisible({
        timeout: 90000,
      });
    });
  });

  test('Migrated ad hoc sub processes', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();

    await test.step('Navigate to processes page', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    const tasksToVerify = ['TaskI', 'TaskJ', 'TaskK'];
    for (const taskId of tasksToVerify) {
      await test.step(`Verify ${taskId} instances`, async () => {
        await page.goto(
          `operate/processes?active=true&incidents=true&processDefinitionId=${targetBpmnProcessId}&processDefinitionVersion=${targetVersion}&elementId=${taskId}`,
        );

        await expect(page.getByText(/\b6 results\b/)).toBeVisible({
          timeout: 90000,
        });
      });
    }
  });

  test('Migrated ai agent task and ad hoc sub processes', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();

    await test.step('Navigate to processes page', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    const tasksToVerify = ['AIAgentTask', 'AIAgentsubprocess'];
    for (const taskId of tasksToVerify) {
      await test.step(`Verify ${taskId} instances`, async () => {
        await page.goto(
          `operate/processes?active=true&incidents=true&processDefinitionId=${targetBpmnProcessId}&processDefinitionVersion=${targetVersion}&elementId=${taskId}`,
        );

        await expect(page.getByText(/\b6 results\b/)).toBeVisible({
          timeout: 90000,
        });
      });
    }
  });

  test('Manual mapping migration', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateProcessMigrationModePage,
  }) => {
    test.slow();
    const sourceVersion = testProcesses.processV2.version.toString();
    const sourceBpmnProcessId = testProcesses.processV2.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;

    await test.step('Filter by process name and version', async () => {
      await operateFiltersPanelPage.selectProcess(sourceBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(sourceVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    await test.step('Select 3 process instances for migration', async () => {
      // Batch selection is disabled while the "Suspended" state filter is
      // active (the default processes view). Turn it off so the row-selection
      // checkboxes render.
      await operateFiltersPanelPage.clickSuspendedInstancesCheckbox();

      await operateProcessesPage.selectProcessInstances(
        MANUAL_MIGRATION_INSTANCE_COUNT,
      );

      await operateProcessesPage.startMigration();
    });

    await test.step('Manually select target process and version', async () => {
      await operateProcessMigrationModePage.targetProcessCombobox.click();
      await operateProcessMigrationModePage
        .getOptionByName(targetBpmnProcessId)
        .click();

      await operateProcessMigrationModePage.clickTargetVersionDropdown();
      await operateProcessMigrationModePage
        .getOptionByName(targetVersion)
        .click();
    });

    await test.step('Manually map flow nodes', async () => {
      await operateProcessMigrationModePage.mapFlowNode(
        'Check payment',
        'Ship Articles 2',
      );

      await operateProcessMigrationModePage.mapFlowNode('Task A', 'Task C2');
      await operateProcessMigrationModePage.mapFlowNode('Task B', 'Task B2');
      await operateProcessMigrationModePage.mapFlowNode('Task C', 'Task A2');
      await operateProcessMigrationModePage.mapFlowNode('Task D', 'Task D2');
      await operateProcessMigrationModePage.mapFlowNode('Task I', 'Task I2');
      await operateProcessMigrationModePage.mapFlowNode('Task J', 'Task J2');
      await operateProcessMigrationModePage.mapFlowNode('Task K', 'Task K2');

      await operateProcessMigrationModePage.mapFlowNode(
        'Message interrupting',
        'Message non-interrupting 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer interrupting',
        'Timer interrupting 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Message non-interrupting',
        'Message interrupting 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer non-interrupting',
        'Timer non-interrupting 2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Message intermediate catch',
        'Message intermediate catch 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer intermediate catch',
        'Timer intermediate catch 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Message intermediate catch B',
        'Message intermediate catch B2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer intermediate catch B',
        'Timer intermediate catch B2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Message event sub process',
        'Message event sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer event sub process',
        'Timer event sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode('Task E', 'Task E2');
      await operateProcessMigrationModePage.mapFlowNode('Task F', 'Task F2');
      await operateProcessMigrationModePage.mapFlowNode(
        'Timer start event',
        'Timer start event 2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Signal intermediate catch',
        'Signal intermediate catch 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Signal start event',
        'Signal start event',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Signal boundary event',
        'Signal boundary event 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Signal event sub process',
        'Signal event sub process 2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Message receive task',
        'Message receive task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Business rule task',
        'Business rule task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Script task',
        'Script task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Send Task',
        'Send Task 2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Event based gateway',
        'Event based gateway 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Exclusive gateway',
        'Exclusive gateway 2',
      );

      await operateProcessMigrationModePage.mapFlowNode(
        'Multi instance sub process',
        'Multi instance sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Multi instance task',
        'Multi instance task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Ad hoc sub process',
        'Ad hoc sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Parallel multi instance Ad hoc sub process',
        'Parallel multi instance Ad hoc sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Sequential multi instance Ad hoc sub process',
        'Sequential multi instance Ad hoc sub process 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'AI agent Task',
        'AI agent Task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'Agent tools',
        'Agent tools 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'AI Agent sub process',
        'AI Agent sub process 2',
      );
    });

    await test.step('Proceed to summary and verify migration details', async () => {
      await operateProcessMigrationModePage.clickNextButton();
      await operateProcessMigrationModePage.verifySummaryNotification({
        instanceCount: MANUAL_MIGRATION_INSTANCE_COUNT,
        sourceBpmnProcessId,
        sourceVersion,
        targetBpmnProcessId,
        targetVersion,
      });
    });

    await test.step('Confirm migration and type MIGRATE', async () => {
      await operateProcessMigrationModePage.clickConfirmButton();
      await operateProcessMigrationModePage.fillMigrationConfirmation(
        'MIGRATE',
      );
      await operateProcessMigrationModePage.clickMigrationConfirmationButton();
      await sleep(2000);
    });

    await test.step('Verify 3 instances migrated to target version', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);
      await waitForAssertion({
        assertion: async () => {
          await expect(
            operateProcessesPage.versionCells(targetVersion),
          ).toHaveCount(3, {timeout: 6000});
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });

    await test.step('Verify remaining instances still at source version', async () => {
      await operateFiltersPanelPage.selectProcess(sourceBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(sourceVersion);
      await waitForAssertion({
        assertion: async () => {
          await expect(page.getByText(/\b3 results\b/)).toBeVisible({
            timeout: 30000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });
  });

  test('Migrated process instances', async ({
    operateFiltersPanelPage,
    operateProcessesPage,
    operateProcessInstancePage,
    operateDiagramPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText).toContainText(
        '3 results',
        {timeout: 30000},
      );

      await operateProcessesPage.clickProcessInstanceLink();
    });

    await test.step('Verify migrated tag is visible on the instance', async () => {
      await expect(operateProcessInstancePage.migratedTag).toBeVisible();
    });

    await test.step('Verify element instances migration', async () => {
      await operateDiagramPage.verifyStateOverlay('SendTask2', 'active', 1);
      await operateDiagramPage.verifyStateOverlay('TaskG', 'active', 1);
      await operateDiagramPage.verifyStateOverlay(
        'BusinessRuleTask2',
        'incidents',
        1,
      );
      await operateDiagramPage.verifyStateOverlay('TaskA2', 'active', 1);
      await operateDiagramPage.verifyStateOverlay('TaskC2', 'active', 1);
      await operateDiagramPage.verifyStateOverlay(
        'MessageReceiveTask2',
        'active',
        1,
      );
      await operateDiagramPage.verifyStateOverlay(
        'MessageIntermediateCatch2',
        'active',
        1,
      );
      await operateDiagramPage.verifyStateOverlay(
        'EventBasedGateway2',
        'active',
        1,
      );
      await operateDiagramPage.verifyStateOverlay(
        'ExclusiveGateway2',
        'incidents',
        1,
      );
      await operateDiagramPage.verifyStateOverlay(
        'SignalIntermediateCatch2',
        'active',
        1,
      );
      await operateDiagramPage.verifyStateOverlay(
        'MultiInstanceSubProcess2',
        'active',
        2,
      );
      await operateDiagramPage.verifyStateOverlay(
        'MultiInstanceTask2',
        'active',
        2,
      );
    });

    await test.step('Verify Business rule task incident migration', async () => {
      await operateProcessInstancePage.verifyIncidents(
        ['Called decision error.'],
        'BusinessRuleTask2',
      );
    });

    await test.step('Verify Exclusive gateway incident migration', async () => {
      await operateProcessInstancePage.verifyIncidents(
        ['Extract value error.'],
        'ExclusiveGateway2',
      );
    });
  });
});

test.describe('Process Instance Migration — suspended target version', () => {
  let instancesToCancel: string[] = [];

  test.beforeEach(() => {
    instancesToCancel = [];
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
    for (const processInstanceKey of instancesToCancel) {
      await cancelProcessInstance(processInstanceKey);
    }
  });

  test('A suspended version is not offered as migration target', async ({
    request,
    operateProcessesPage,
    operateProcessMigrationModePage,
  }) => {
    const processDefinitionId = uniquePrefixedId('qa-pd-suspend-ui-migrate');
    const sourceVersion = await deployUserTaskProcess(processDefinitionId);
    const instance = await createInstanceOnceDeployed(processDefinitionId, 1);
    instancesToCancel.push(instance.processInstanceKey);
    await expectProcessInstanceCount(
      request,
      {processDefinitionKey: sourceVersion.processDefinitionKey},
      1,
    );
    const suspendedVersion = await deployUserTaskProcess(
      processDefinitionId,
      '-v2',
    );
    await suspendDefinitionAndWait(
      request,
      suspendedVersion.processDefinitionKey,
    );
    // An active process matching the same search proves the target list has
    // loaded when the suspended one is found missing from it.
    const controlProcessDefinitionId = `${processDefinitionId}-control`;
    const controlProcess = await deployUserTaskProcess(
      controlProcessDefinitionId,
    );
    await expectProcessDefinitionStateByKey(
      request,
      controlProcess.processDefinitionKey,
      'ACTIVE',
    );

    await test.step('The process is not offered while its only other version is suspended', async () => {
      await operateProcessesPage.gotoWithDefinitionSuspension({
        process: processDefinitionId,
        version: '1',
        active: 'true',
        incidents: 'true',
      });
      await operateProcessesPage.selectProcessInstances(1);
      const sameProcessTargetsLoaded =
        operateProcessMigrationModePage.waitForSameProcessTargets(
          processDefinitionId,
        );
      await operateProcessesPage.startMigration();
      await sameProcessTargetsLoaded;
      await operateProcessMigrationModePage.searchTargetProcess(
        processDefinitionId,
      );
      await expect(operateProcessMigrationModePage.listedOptions).toHaveText([
        controlProcessDefinitionId,
      ]);
    });

    await test.step('Only the active version is offered once one is deployed', async () => {
      const activeVersion = await deployUserTaskProcess(
        processDefinitionId,
        '-v3',
      );
      await expectProcessDefinitionStateByKey(
        request,
        activeVersion.processDefinitionKey,
        'ACTIVE',
      );

      await operateProcessesPage.gotoWithDefinitionSuspension({
        process: processDefinitionId,
        version: '1',
        active: 'true',
        incidents: 'true',
      });
      await operateProcessesPage.selectProcessInstances(1);
      const sameProcessTargetsLoaded =
        operateProcessMigrationModePage.waitForSameProcessTargets(
          processDefinitionId,
        );
      await operateProcessesPage.startMigration();
      await sameProcessTargetsLoaded;
      await operateProcessMigrationModePage.searchTargetProcess(
        processDefinitionId,
      );
      await expect(operateProcessMigrationModePage.listedOptions).toHaveText([
        controlProcessDefinitionId,
        `${processDefinitionId}-v3`,
      ]);
      await operateProcessMigrationModePage
        .getOptionByName(`${processDefinitionId}-v3`)
        .click();
      await operateProcessMigrationModePage.clickTargetVersionDropdown();
      await expect(operateProcessMigrationModePage.listedOptions).toHaveText([
        '3',
      ]);
    });
  });
});
