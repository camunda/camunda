/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

/**
 * Generates the screenshots for the Operate "Delete resources" docs page:
 * https://docs.camunda.io/docs/next/components/operate/userguide/delete-resources/
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {
	mockGetDecisionDefinitionXmlEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {addCallouts} from '../callouts';
import {getScreenshotPath} from '../screenshot-path';
import {OPERATE_NOW} from './operate-now';
import {operateBaseHandlers} from './operate-base-handlers';
import {readResource} from './read-resource';
import {ORDER_PROCESS_DEFINITIONS} from './order-process-definitions';
import {processDefinitionsHandler} from './process-definitions-handler';
import {waitForAnimations} from './wait-for-animations';

const DECISION_DEFINITIONS = [
	['invoiceClassification', 'Invoice Classification', 2, '2251799813687886'],
	['invoiceClassification', 'Invoice Classification', 1, '2251799813687196'],
	['invoiceAssignApprover', 'Assign Approver Group', 2, '2251799813687885'],
	['invoiceAssignApprover', 'Assign Approver Group', 1, '2251799813687195'],
	['amountToString', 'Convert amount to string', 1, '2251799813687887'],
].map(([decisionDefinitionId, name, version, decisionDefinitionKey]) =>
	createDecisionDefinition({
		decisionDefinitionId: String(decisionDefinitionId),
		name: String(name),
		version: Number(version),
		decisionRequirementsId: 'invoiceBusinessDecisions',
		decisionRequirementsName: undefined,
		decisionDefinitionKey: String(decisionDefinitionKey),
		decisionRequirementsKey: `drg-${decisionDefinitionKey}`,
	}),
);

const PROCESS_SEARCH = '?process=orderProcess&version=1&active=true&incidents=true&canceled=true&completed=true';
const DECISION_SEARCH =
	'?evaluated=true&failed=true&decisionDefinitionId=invoiceClassification&decisionDefinitionVersion=2';

const screenshotPath = (fileName: string) =>
	getScreenshotPath({baseUrl: import.meta.url, folder: 'delete-resources', fileName});

test.beforeEach(async ({network, page}) => {
	await page.clock.setFixedTime(OPERATE_NOW);
	network.use(...operateBaseHandlers());
	network.use(
		processDefinitionsHandler(ORDER_PROCESS_DEFINITIONS),
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(readResource('orderProcess.bpmn'))}),
		mockQueryDecisionDefinitionsEndpoint({
			successResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse({items: DECISION_DEFINITIONS})),
		}),
		mockGetDecisionDefinitionXmlEndpoint({
			successResponse: HttpResponse.text(readResource('invoiceBusinessDecisions.dmn')),
		}),
	);
});

test.describe('delete-resources', () => {
	test('delete-resources-process-filters', async ({operatePreviewProcessesPage, page}) => {
		await operatePreviewProcessesPage.goto('?active=true&incidents=true&canceled=true&completed=true');
		await expect(operatePreviewProcessesPage.processCombobox).toBeVisible();

		await addCallouts(page, [
			{label: 'Name', target: operatePreviewProcessesPage.processCombobox, side: 'right'},
			{label: 'Version', target: operatePreviewProcessesPage.versionCombobox, side: 'right'},
		]);

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-process-filters.png')});
	});

	test('delete-resources-process-button', async ({operatePreviewProcessesPage, page}) => {
		await operatePreviewProcessesPage.goto(PROCESS_SEARCH);
		await expect(operatePreviewProcessesPage.diagramElement('checkPayment')).toBeVisible();
		await expect(operatePreviewProcessesPage.deleteDefinitionButton('Order process - Version 1')).toBeEnabled();

		await addCallouts(page, [
			{
				label: 'Delete',
				target: operatePreviewProcessesPage.deleteDefinitionButton('Order process - Version 1'),
				side: 'left',
			},
		]);

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-process-button.png')});
	});

	test('delete-resources-process-modal', async ({operatePreviewProcessesPage, page}) => {
		await operatePreviewProcessesPage.goto(PROCESS_SEARCH);
		await expect(operatePreviewProcessesPage.diagramElement('checkPayment')).toBeVisible();
		await operatePreviewProcessesPage.deleteDefinitionButton('Order process - Version 1').click();
		await operatePreviewProcessesPage.deleteDefinitionConfirmation.click();
		await expect(operatePreviewProcessesPage.confirmDeleteDefinitionButton).toBeEnabled();

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-process-modal.png')});
	});

	test('delete-resources-decision-filters', async ({operateDecisionsPage, page}) => {
		await operateDecisionsPage.goto('?evaluated=true&failed=true');
		await expect(operateDecisionsPage.decisionNameCombobox).toBeVisible();

		await addCallouts(page, [
			{label: 'Name', target: operateDecisionsPage.decisionNameCombobox, side: 'right'},
			{label: 'Version', target: operateDecisionsPage.decisionVersionCombobox, side: 'right'},
		]);

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-decision-filters.png')});
	});

	test('delete-resources-decision-button', async ({operateDecisionsPage, page}) => {
		await operateDecisionsPage.goto(DECISION_SEARCH);
		await expect(operateDecisionsPage.deleteDefinitionButton).toBeEnabled();
		await expect(operateDecisionsPage.decisionTableHitPolicy).toBeVisible();

		await addCallouts(page, [{label: 'Delete', target: operateDecisionsPage.deleteDefinitionButton, side: 'left'}]);

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-decision-button.png')});
	});

	test('delete-resources-decision-modal', async ({operateDecisionsPage, page}) => {
		await operateDecisionsPage.goto(DECISION_SEARCH);
		await expect(operateDecisionsPage.deleteDefinitionButton).toBeEnabled();
		await expect(operateDecisionsPage.decisionTableHitPolicy).toBeVisible();
		await operateDecisionsPage.deleteDefinitionButton.click();
		await operateDecisionsPage.confirmation.click();
		await expect(operateDecisionsPage.confirmDeleteButton).toBeEnabled();

		await waitForAnimations(page);
		await page.screenshot({path: screenshotPath('delete-resources-decision-modal.png')});
	});
});
