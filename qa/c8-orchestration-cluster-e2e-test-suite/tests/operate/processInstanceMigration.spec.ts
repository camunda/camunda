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
  deployWithProcessId,
  createInstances,
  cancelProcessInstance,
} from 'utils/zeebeClient';
import {captureScreenshot, captureFailureVideo} from '@setup';
import {navigateToApp, validateURL} from '@pages/UtilitiesPage';
import {sleep} from 'utils/sleep';
import {waitForAssertion} from 'utils/waitForAssertion';
import {CreateProcessInstanceResponse} from '@camunda8/sdk/dist/c8/lib/C8Dto';
import type {TaskCard} from '@pages/TaskPanelPage';
import {parseAssignedTasksFromFile} from 'utils/bpmn';

const PROCESS_INSTANCE_COUNT = 10;
const AUTO_MIGRATION_INSTANCE_COUNT = 6;
const MANUAL_MIGRATION_INSTANCE_COUNT = 3;
const PARALLEL_INSTANCE_COUNT = 1;

type ProcessDeployment = {
  readonly bpmnProcessId: string;
  readonly version: number;
};

type TestProcesses = {
  readonly processV1: ProcessDeployment;
  readonly processV2: ProcessDeployment;
  readonly processV3: ProcessDeployment;
};

type TestParallelProcesses = {
  readonly parallelProcessV1: ProcessDeployment;
  readonly parallelProcessV2: ProcessDeployment;
};

let testProcesses: TestProcesses;
let testParallelProcesses: TestParallelProcesses;
let processes: CreateProcessInstanceResponse[][] = [];
let parallelProcesses: CreateProcessInstanceResponse[] = [];

// Task cards parsed from BPMN fixtures — single source of truth for task names and assignees.
const sourceTaskCards: TaskCard[] = parseAssignedTasksFromFile(
  './resources/parallel_tasks_jw_v1.bpmn',
);

const targetTaskCards: TaskCard[] = parseAssignedTasksFromFile(
  './resources/parallel_tasks_jw_v2.bpmn',
);

test.describe.serial('Process Instance Migration', () => {
  test.beforeAll(async () => {
    // Use a run-unique suffix so each test run deploys a fresh, isolated set
    // of process definitions. This avoids Operate's auto-migration picking up
    // stale versions from prior runs (which share the same bpmnProcessId).
    // The random suffix guards against v1-mode and v2-mode running concurrently
    // and calling Date.now() within the same millisecond.
    const runId =
      Date.now().toString(36) + Math.random().toString(36).slice(2, 6);
    const orderProcessId = `orderProcessMigration_${runId}`;
    const newOrderProcessId = `newOrderProcessMigration_${runId}`;

    const newProcessMigrationV1 = await deployWithProcessId(
      './resources/orderProcessMigration_v_1.bpmn',
      orderProcessId,
    );
    const processV1: ProcessDeployment = {
      bpmnProcessId: newProcessMigrationV1.processes[0].processDefinitionId,
      version: newProcessMigrationV1.processes[0].processDefinitionVersion,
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

    // Deploy v2 under the same process ID as v1 so Operate treats it as
    // version 2 of the same process — the intended migration target.
    const newProcessMigrationV2 = await deployWithProcessId(
      './resources/orderProcessMigration_v_2.bpmn',
      orderProcessId,
    );
    const processV2: ProcessDeployment = {
      bpmnProcessId: newProcessMigrationV2.processes[0].processDefinitionId,
      version: newProcessMigrationV2.processes[0].processDefinitionVersion,
    };

    const newProcessMigrationV3 = await deployWithProcessId(
      './resources/orderProcessMigration_v_3.bpmn',
      newOrderProcessId,
    );
    expect(processV2.version).toBeGreaterThan(processV1.version);

    const processV3: ProcessDeployment = {
      bpmnProcessId: newProcessMigrationV3.processes[0].processDefinitionId,
      version: newProcessMigrationV3.processes[0].processDefinitionVersion,
    };

    testProcesses = {
      processV1,
      processV2,
      processV3,
    };
    await sleep(2000);
  });

  test.beforeEach(async ({page, loginPage, operateHomePage}) => {
    await navigateToApp(page, 'operate');
    await loginPage.login('demo', 'demo');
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
    operateOperationPanelPage,
    operateProcessMigrationModePage,
  }) => {
    test.slow();
    const sourceVersion = testProcesses.processV1.version.toString();
    const sourceBpmnProcessId = testProcesses.processV1.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;

    await test.step('Filter by process name and version', async () => {
      await waitForAssertion({
        assertion: async () => {
          await operateFiltersPanelPage.selectProcess(sourceBpmnProcessId);
          await sleep(1000);
          await operateFiltersPanelPage.selectVersion(sourceVersion);
          await expect
            .poll(() =>
              operateFiltersPanelPage.processVersionFilter.innerText(),
            )
            .toBe(sourceVersion);
          await expect(operateProcessesPage.resultsText.first()).toBeVisible({
            timeout: 10000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });

    await test.step('Select first 6 process instances for migration', async () => {
      await operateProcessesPage.selectProcessInstances(
        AUTO_MIGRATION_INSTANCE_COUNT,
      );

      await operateProcessesPage.startMigration();
    });

    await test.step('Verify target process is preselected with auto-mapping and Complete Migration', async () => {
      await expect(
        operateProcessMigrationModePage.targetProcessCombobox,
      ).toHaveValue(targetBpmnProcessId);

      await expect(
        operateProcessMigrationModePage.targetVersionDropdown,
      ).toHaveText(targetVersion, {
        useInnerText: true,
      });

      await operateProcessMigrationModePage.verifyFlowNodeMappings([
        {
          label: 'target element for check payment',
          targetValue: 'checkPayment',
        },
        {
          label: 'target element for ship articles',
          targetValue: 'shipArticles',
        },
        {
          label: 'target element for request for payment',
          targetValue: 'requestForPayment',
        },
        {label: 'target element for task a', targetValue: 'TaskA'},
        {label: 'target element for task b', targetValue: 'TaskB'},
        {label: 'target element for task c', targetValue: 'TaskC'},
        {label: 'target element for task d', targetValue: 'TaskD'},
        {
          label: 'target element for message interrupting',
          targetValue: 'MessageInterrupting',
        },
        {
          label: 'target element for timer interrupting',
          targetValue: 'TimerInterrupting',
        },
        {
          label: 'target element for message non-interrupting',
          targetValue: 'MessageNonInterrupting',
        },
        {
          label: 'target element for timer non-interrupting',
          targetValue: 'TimerNonInterrupting',
        },
        {
          label: /target element for message intermediate catch$/i,
          targetValue: 'MessageIntermediateCatch',
        },
        {
          label: /target element for timer intermediate catch$/i,
          targetValue: 'TimerIntermediateCatch',
        },
        {
          label: 'target element for message event sub process',
          targetValue: 'MessageEventSubProcess',
        },
        {
          label: 'target element for timer event sub process',
          targetValue: 'TimerEventSubProcess',
        },
        {label: 'target element for task e', targetValue: 'TaskE'},
        {label: 'target element for task f', targetValue: 'TaskF'},
        {
          label: 'target element for message receive task',
          targetValue: 'MessageReceiveTask',
        },
        {
          label: 'target element for business rule task',
          targetValue: 'BusinessRuleTask',
        },
        {label: 'target element for script task', targetValue: 'ScriptTask'},
        {label: 'target element for send task', targetValue: 'SendTask'},
        {
          label: 'target element for timer start event',
          targetValue: 'TimerStartEvent',
        },
        {
          label: 'target element for signal start event',
          targetValue: 'SignalStartEvent',
        },
        {
          label: 'target element for signal boundary event',
          targetValue: 'SignalBoundaryEvent',
        },
        {
          label: 'target element for signal intermediate catch',
          targetValue: 'SignalIntermediateCatch',
        },
        {
          label: 'target element for signal event sub process',
          targetValue: 'SignalEventSubProcess',
        },
        {
          label: 'target element for error event sub process',
          targetValue: 'ErrorEventSubProcess',
        },
        {
          label: 'target element for error start event',
          targetValue: 'ErrorStartEvent',
        },
        {label: 'target element for task g', targetValue: 'TaskG'},
        {label: 'target element for sub process', targetValue: 'SubProcess'},
        {
          label: 'target element for multi instance sub process',
          targetValue: 'MultiInstanceSubProcess',
        },
        {
          label: 'target element for multi instance task',
          targetValue: 'MultiInstanceTask',
        },
        {
          label: 'target element for compensation task',
          targetValue: 'CompensationTask',
        },
        {
          label: 'target element for compensation boundary event',
          targetValue: 'CompensationBoundaryEvent',
        },
        {
          label: 'target element for message start event',
          targetValue: 'MessageStartEvent',
        },
        {
          label: 'target element for ai agent task',
          targetValue: 'AIAgentTask',
        },
        {
          label: 'target element for ai agent subprocess',
          targetValue: 'AIAgentsubprocess',
        },
      ]);

      await operateProcessMigrationModePage.completeProcessInstanceMigration();
    });

    await test.step('Verify migration operation is created and completes', async () => {
      await expect(operateOperationPanelPage.operationList).toBeVisible({
        timeout: 30000,
      });
      await sleep(500);
    });

    await test.step('Verify 6 instances migrated to target version', async () => {
      await operateOperationPanelPage.expandOperationsPanel();

      const operationEntry = operateOperationPanelPage
        .getMigrationOperationEntry(6)
        .first();

      await expect(operationEntry).toBeVisible({timeout: 120000});

      await operateOperationPanelPage.clickOperationLink(operationEntry);

      await validateURL(page, /operationId=/);

      await waitForAssertion({
        assertion: async () => {
          await expect(page.getByText('6 results')).toBeVisible({
            timeout: 30000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });

      await expect(operateProcessesPage.getVersionCells('2')).toHaveCount(6, {
        timeout: 30000,
      });
    });
  });

  test('Migrated event sub processes', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateOperationPanelPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV2.bpmnProcessId;
    const targetVersion = testProcesses.processV2.version.toString();

    await test.step('Navigate to processes and expand operations panel', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });

      await operateOperationPanelPage.expandOperationIdField();
    });

    await test.step('Verify TaskF instances', async () => {
      await page.goto(
        `operate/processes?active=true&incidents=true&process=${targetBpmnProcessId}&version=${targetVersion}&flowNodeId=TaskF`,
      );

      await waitForAssertion({
        assertion: async () => {
          await expect(page.getByText('6 results')).toBeVisible({
            timeout: 30000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });
  });

  // Skipped (https://github.com/camunda/camunda/issues/54020): on 8.8 the target
  // diagram orderProcessMigration_v_2.bpmn has no ad hoc sub-process to map to.
  test.skip('Migrated ad hoc sub processes', async ({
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

        await waitForAssertion({
          assertion: async () => {
            await expect(page.getByText('6 results')).toBeVisible({
              timeout: 30000,
            });
          },
          onFailure: async () => {
            await page.reload();
          },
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
          `operate/processes?active=true&incidents=true&process=${targetBpmnProcessId}&version=${targetVersion}&flowNodeId=${taskId}`,
        );

        // AIAgentTask/AIAgentsubprocess can take longer than other elements
        // to propagate through Operate's index. Reload on failure to clear
        // stale state rather than holding a single 90s assertion.
        await waitForAssertion({
          assertion: async () => {
            await expect(page.getByText('6 results')).toBeVisible({
              timeout: 30000,
            });
          },
          onFailure: async () => {
            await page.reload();
          },
        });
      });
    }
  });

  test('Manual mapping migration', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateOperationPanelPage,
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

      await operateProcessMigrationModePage.targetVersionDropdown.click();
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
        'AI Agent Task',
        'AI Agent Task 2',
      );
      await operateProcessMigrationModePage.mapFlowNode(
        'AI Agent subprocess',
        'AI Agent subprocess 2',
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

    await test.step('Verify migration operation is created and completes', async () => {
      await operateOperationPanelPage.waitForOperationToComplete();
    });

    await test.step('Verify 3 instances migrated to target version', async () => {
      const operationEntry = operateOperationPanelPage
        .getMigrationOperationEntry(3)
        .first();

      await expect(operationEntry).toBeVisible({
        timeout: 120000,
      });

      await operateOperationPanelPage.clickOperationLink(operationEntry);

      await validateURL(page, /operationId=/);

      await expect(
        operateProcessesPage.getVersionCells(targetVersion),
      ).toHaveCount(3, {
        timeout: 30000,
      });
    });

    await test.step('Verify remaining instances still at source version', async () => {
      await operateFiltersPanelPage.clickResetFilters();

      await operateFiltersPanelPage.selectProcess(sourceBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(sourceVersion);
      await expect(page.getByText(/3 results/i)).toBeVisible({
        timeout: 30000,
      });
    });
  });

  // Skipped due to bug #59919: https://github.com/camunda/camunda/issues/59919
  // Operate's v1 flow-node-metadata endpoint permanently reports incident: null /
  // incidentCount: 0 for a migrated flow node (BusinessRuleTask2) that is genuinely
  // in INCIDENT state, so the popover's "Incident" heading never renders. This is a
  // product data inconsistency, not test flakiness — the trace for run 35550333876
  // shows all 22 metadata polls over ~6 minutes returning an identical incident-null
  // body, so no retry budget can make this pass. Re-enable once #59919 is fixed.
  test.skip('Migrated tasks', async ({
    operateFiltersPanelPage,
    operateProcessesPage,
    operateDiagramPage,
    page,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to first migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });

      await operateProcessesPage.clickProcessInstanceLink();
      await operateDiagramPage.resetDiagramZoomButton.click();
    });

    await test.step('Verify Send task migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('SendTask2', {
        hiddenText: 'expected worker failure',
      });
    });

    await test.step('Verify Task G migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('TaskG', {
        expectedText: 'endDate',
        hiddenText: '"endDate": "null"',
      });
    });

    await test.step('Verify Business rule task incident migration', async () => {
      // Polling the popover directly (the previous approach here) waits on
      // the v1 flow-node-metadata endpoint, which can lag well behind the
      // engine actually raising the incident on the migrated element - see
      // #59919/#63043, where 6- then 12-attempt popover-only retry budgets
      // both exhausted without the incident ever appearing. The flow node's
      // incidents overlay reflects a different, faster-updating signal
      // (Operate repolls per-flow-node statistics every 5s while the
      // instance is running), so wait for that first; only once the engine
      // has actually raised the incident does it make sense to poll the
      // popover for it. This mirrors the pattern already proven on
      // stable/8.7 (see #63043), which passed in 7.1s with zero retries
      // needed in the same nightly window this branch was still failing.
      await waitForAssertion({
        assertion: async () => {
          await expect(
            operateDiagramPage.getIncidentsOverlay('BusinessRuleTask2'),
          ).toBeVisible({timeout: 60000});
        },
        onFailure: async () => {
          await sleep(5000);
          await page.reload();
          await operateDiagramPage.resetDiagramZoomButton.click();
        },
        maxRetries: 2,
      });

      // Once the overlay statistic shows the incident, the flow node's popover
      // still reads from the slower v1 flow-node-metadata endpoint. Under heavy
      // nightly load on the shared cluster that endpoint can lag the overlay by
      // well over a minute (the same Operate build clears this in seconds on the
      // less-loaded v1-mode run), so widen the reload budget rather than let a
      // ~100s lag fail an otherwise-correct migration.
      await waitForAssertion({
        assertion: async () => {
          await operateDiagramPage.clickFlowNode('BusinessRuleTask2');
          await operateDiagramPage.verifyIncidentInPopover(
            /invalid.*decision/i,
          );
        },
        onFailure: async () => {
          await sleep(5000);
          await page.reload();
          await operateDiagramPage.resetDiagramZoomButton.click();
        },
        maxRetries: 20,
      });
    });
  });

  test('Migrated message events', async ({
    operateFiltersPanelPage,
    operateProcessesPage,
    operateDiagramPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to first migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });

      await operateProcessesPage.clickProcessInstanceLink();
      await operateDiagramPage.resetDiagramZoomButton.click();
    });

    await test.step('Verify Task A2 correlation key migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('TaskA2', {
        expectedText: [
          '"correlationKey": "mySecondCorrelationKey"',
          '"messageName": "Message_2",',
        ],
      });
    });

    await test.step('Verify Task C2 correlation key migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('TaskC2', {
        expectedText: [
          '"correlationKey": "myFirstCorrelationKey"',
          '"messageName": "Message_1",',
        ],
      });
    });

    await test.step('Verify Message receive task migration', async () => {
      await sleep(500);
      await operateDiagramPage.verifyFlowNodeMetadata('MessageReceiveTask2', {
        expectedText: [
          '"correlationKey": "myFirstCorrelationKey"',
          '"messageName": "Message_5",',
        ],
      });
    });

    await test.step('Verify Message intermediate catch event migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata(
        'MessageIntermediateCatch2',
        {
          expectedText: [
            '"correlationKey": "myFirstCorrelationKey"',
            '"messageName": "Message_3",',
          ],
        },
      );
    });
  });

  test('Migrated gateways', async ({
    operateFiltersPanelPage,
    operateProcessesPage,
    operateDiagramPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to first migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });

      await operateProcessesPage.clickProcessInstanceLink();
      await operateDiagramPage.resetDiagramZoomButton.click();
    });

    await test.step('Verify Event based gateway correlation key update', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('EventBasedGateway2', {
        expectedText: [
          '"correlationKey": "myFirstCorrelationKey"',
          '"messageName": "Message_3",',
        ],
      });
    });

    await test.step('Verify Exclusive gateway incident migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata('ExclusiveGateway2', {
        expectedText: '"hasIncident": true,',
      });
    });
  });

  test('Migrated signal elements', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateDiagramPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(page.getByText('results').first()).toBeVisible({
        timeout: 30000,
      });

      await operateProcessesPage.clickProcessInstanceLink();
      await operateDiagramPage.resetDiagramZoomButton.click();
    });

    await test.step('Verify signal intermediate catch event migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata(
        'SignalIntermediateCatch2',
        {
          expectedText: 'endDate',
          hiddenText: '"endDate": "null"',
        },
      );
    });
  });

  test('Migrated multi instance elements', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateDiagramPage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to migrated process instance', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(page.getByText('results').first()).toBeVisible({
        timeout: 30000,
      });

      await operateProcessesPage.clickProcessInstanceLink();
      await operateDiagramPage.resetDiagramZoomButton.click();
    });

    await test.step('Verify multi instance sub process migration', async () => {
      await operateDiagramPage.verifyFlowNodeMetadata(
        'MultiInstanceSubProcess2',
        {
          expectedText: 'endDate',
          hiddenText: '"endDate": "null"',
          isSubProcess: true,
        },
      );
    });

    await test.step('Verify multi instance task migration', async () => {
      const executionCount =
        operateDiagramPage.getStateOverlay('MultiInstanceTask2');
      await expect(executionCount.locator('span')).toHaveText('2');
    });
  });

  test('Verify migrated tag on process instance', async ({
    page,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateProcessInstancePage,
  }) => {
    const targetBpmnProcessId = testProcesses.processV3.bpmnProcessId;
    const targetVersion = testProcesses.processV3.version.toString();

    await test.step('Navigate to target process instances and apply filter to retrieve processes', async () => {
      await operateFiltersPanelPage.selectProcess(targetBpmnProcessId);
      await operateFiltersPanelPage.selectVersion(targetVersion);

      await expect(page.getByText('3 results')).toBeVisible({timeout: 30000});
    });

    await test.step('Open first migrated instance', async () => {
      await operateProcessesPage.clickProcessInstanceLink();
    });

    await test.step('Verify migrated tag is visible on the instance', async () => {
      await expect(operateProcessInstancePage.migratedTag).toBeVisible();
    });
  });
});

test.describe('Parallel job-based user task migration', () => {
  test.beforeAll(async () => {
    // A run-unique process id keeps retries and reused clusters from adding
    // versions on top of an earlier run's definitions.
    const processId = `parallel_tasks_jw_${Date.now().toString(36)}${Math.random()
      .toString(36)
      .slice(2, 6)}`;
    await deploy(['./resources/job-worker-id-form.form']);
    const parallelV1Deploy = await deployWithProcessId(
      './resources/parallel_tasks_jw_v1.bpmn',
      processId,
    );
    const parallelProcessV1: ProcessDeployment = {
      bpmnProcessId: parallelV1Deploy.processes[0].processDefinitionId,
      version: parallelV1Deploy.processes[0].processDefinitionVersion,
    };

    parallelProcesses = await createInstances(
      parallelProcessV1.bpmnProcessId,
      parallelProcessV1.version,
      PARALLEL_INSTANCE_COUNT,
    );

    // Redeploying with the same bpmnProcessId — Zeebe auto-increments the version to V2.
    const parallelV2Deploy = await deployWithProcessId(
      './resources/parallel_tasks_jw_v2.bpmn',
      processId,
    );
    const parallelProcessV2: ProcessDeployment = {
      bpmnProcessId: parallelV2Deploy.processes[0].processDefinitionId,
      version: parallelV2Deploy.processes[0].processDefinitionVersion,
    };

    expect(parallelProcessV2.version).toBeGreaterThan(
      parallelProcessV1.version,
    );

    testParallelProcesses = {parallelProcessV1, parallelProcessV2};
  });

  test.afterEach(async ({page}, testInfo) => {
    await captureScreenshot(page, testInfo);
    await captureFailureVideo(page, testInfo);
  });

  test.afterAll(async () => {
    // The test completes some of these instances, so they may already be gone.
    await Promise.all(
      parallelProcesses.map((p) =>
        cancelProcessInstance(p.processInstanceKey, {ignoreNotFound: true}),
      ),
    );
  });

  test('Migrate parallel job-based user tasks to Camunda user tasks', async ({
    page,
    operateHomePage,
    operateFiltersPanelPage,
    operateProcessesPage,
    operateProcessMigrationModePage,
    tasklistHeader,
    taskPanelPage,
    taskDetailsPage,
    loginPage,
  }) => {
    test.slow();

    const sourceVersion =
      testParallelProcesses.parallelProcessV1.version.toString();
    const targetVersion =
      testParallelProcesses.parallelProcessV2.version.toString();
    const bpmnProcessId = testParallelProcesses.parallelProcessV1.bpmnProcessId;
    // totalV2InstanceCount = original V2 instances + migrated V1→V2 instances
    const totalV2InstanceCount = 2 * PARALLEL_INSTANCE_COUNT;

    // Create V2 instances (Camunda user tasks) so Tasklist has tasks to assert on
    // before migration — V1 job-based tasks are not visible in Tasklist.
    const v2Instances = await createInstances(
      testParallelProcesses.parallelProcessV2.bpmnProcessId,
      testParallelProcesses.parallelProcessV2.version,
      PARALLEL_INSTANCE_COUNT,
    );
    // Track V2 instances so afterAll cancels them on test failure.
    parallelProcesses.push(...v2Instances);

    await test.step('Verify Tasklist tasks before migration', async () => {
      await navigateToApp(page, 'tasklist');
      await loginPage.login('demo', 'demo');
      await tasklistHeader.clickTasksTab();
      await taskPanelPage.filterBy('All open tasks');

      // Poll until Camunda user tasks from V2 instances are indexed in Tasklist.
      await waitForAssertion({
        assertion: async () => {
          // V2 instances have Camunda user tasks visible in Tasklist;
          // V1 instances have job-based tasks which are not shown.
          await taskPanelPage.assertTaskCardsPresent(targetTaskCards, {
            expectedCount: PARALLEL_INSTANCE_COUNT,
          });
          await taskPanelPage.assertTaskCardsAbsent(sourceTaskCards);
        },
        onFailure: async () => {
          await page.reload();
        },
        maxRetries: 10,
      });
    });

    await test.step('Filter by source process and version 1', async () => {
      await navigateToApp(page, 'operate');
      await loginPage.login('demo', 'demo');
      await operateHomePage.clickProcessesTab();
      await operateFiltersPanelPage.selectProcess(bpmnProcessId);

      // Wait for the version dropdown to be fully populated after process selection.
      await sleep(1000);

      await operateFiltersPanelPage.selectVersion(sourceVersion);
      await expect(operateProcessesPage.resultsText.first()).toBeVisible({
        timeout: 30000,
      });
    });

    await test.step(`Select ${PARALLEL_INSTANCE_COUNT} instance(s) and start migration`, async () => {
      await operateProcessesPage.selectProcessInstances(
        PARALLEL_INSTANCE_COUNT,
      );
      await operateProcessesPage.startMigration();
    });

    await test.step('Select target version 2 (same process)', async () => {
      await expect(
        operateProcessMigrationModePage.targetProcessCombobox,
      ).toHaveValue(bpmnProcessId);

      await operateProcessMigrationModePage.targetVersionDropdown.click();
      await operateProcessMigrationModePage
        .getOptionByName(targetVersion)
        .click();
      await expect(
        operateProcessMigrationModePage.targetVersionDropdown,
      ).toHaveText(targetVersion, {useInnerText: true});
    });

    await test.step('Map renamed flow node: Embedded → Embedded new', async () => {
      await operateProcessMigrationModePage.mapFlowNode(
        'Embedded',
        'Embedded new',
      );
    });

    await test.step('Verify auto-mapped flow nodes', async () => {
      await operateProcessMigrationModePage.verifyFlowNodeMappings([
        {
          label: /target element for camunda form/i,
          targetValue: 'camunda_form',
        },
        {
          label: /target element for external form/i,
          targetValue: 'external_form',
        },
      ]);
    });

    await test.step('Review summary and confirm migration', async () => {
      await operateProcessMigrationModePage.clickNextButton();

      await operateProcessMigrationModePage.verifySummaryNotification({
        instanceCount: PARALLEL_INSTANCE_COUNT,
        sourceBpmnProcessId: bpmnProcessId,
        sourceVersion,
        targetBpmnProcessId: bpmnProcessId,
        targetVersion,
      });

      await operateProcessMigrationModePage.clickConfirmButton();
      await operateProcessMigrationModePage.fillMigrationConfirmation(
        'MIGRATE',
      );
      await operateProcessMigrationModePage.clickMigrationConfirmationButton();
    });

    await test.step('Verify migrated instances appear in Operate at version 2', async () => {
      await navigateToApp(page, 'operate');
      await loginPage.login('demo', 'demo');
      await operateHomePage.clickProcessesTab();
      await operateFiltersPanelPage.selectProcess(bpmnProcessId);

      // Wait for the version dropdown to be fully populated after process selection.
      await sleep(1000);

      await operateFiltersPanelPage.selectVersion(targetVersion);

      await waitForAssertion({
        assertion: async () => {
          await expect(
            page.getByText(`${totalV2InstanceCount} results`),
          ).toBeVisible({
            timeout: 3000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });

      await expect(
        operateProcessesPage.getVersionCells(targetVersion),
      ).toHaveCount(totalV2InstanceCount, {timeout: 30000});
    });

    await test.step('Navigate to Tasklist and verify migrated Camunda user task cards with assignees', async () => {
      await navigateToApp(page, 'tasklist');
      await loginPage.login('demo', 'demo');
      await tasklistHeader.clickTasksTab();
      await taskPanelPage.filterBy('All open tasks');

      // Poll until migrated Camunda user tasks are indexed in Tasklist.
      await waitForAssertion({
        assertion: async () => {
          await taskPanelPage.assertTaskCardsPresent(targetTaskCards, {
            expectedCount: totalV2InstanceCount,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
        maxRetries: 10,
      });
    });

    await test.step('Open each task, unassign, assign to self, and complete', async () => {
      const taskNames = targetTaskCards.map((task) => task.name);

      for (const taskName of taskNames) {
        for (let i = 0; i < totalV2InstanceCount; i++) {
          // Always click .nth(0) — the completed task disappears so the next one shifts up
          const cards = taskPanelPage.availableTasks.getByText(taskName, {
            exact: true,
          });
          await cards.nth(0).click();

          await taskDetailsPage.unassignReassignToMeAndComplete();

          // The list can still show the completed task for a while; clicking it
          // again opens a task with no Unassign button.
          await expect(cards).toHaveCount(totalV2InstanceCount - i - 1, {
            timeout: 60000,
          });
        }
      }

      // After all tasks complete, the result (manualTask) auto-fires and all instances end.
      await taskPanelPage.filterBy('All open tasks');
      await expect(
        taskPanelPage.availableTasks.getByText(bpmnProcessId),
      ).toHaveCount(0);
    });

    await test.step(`Verify ${totalV2InstanceCount} process instance(s) are completed in Operate`, async () => {
      await navigateToApp(page, 'operate');
      await loginPage.login('demo', 'demo');
      await operateHomePage.clickProcessesTab();
      await operateFiltersPanelPage.selectProcess(bpmnProcessId);

      // Wait for the version dropdown to be fully populated after process selection.
      await sleep(1000);

      await operateFiltersPanelPage.selectVersion(targetVersion);
      await operateFiltersPanelPage.clickCompletedInstancesCheckbox();

      await waitForAssertion({
        assertion: async () => {
          await expect(
            page.getByText(`${totalV2InstanceCount} results`),
          ).toBeVisible({
            timeout: 3000,
          });
        },
        onFailure: async () => {
          await page.reload();
        },
      });
    });
  });
});
