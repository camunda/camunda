/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {z} from 'zod';
import {test, expect} from '#/pw-modules/test-extend';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createListenerJob} from '#/shared-test-modules/api-mocks/jobs';
import {createAuditLog, createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryJobsEndpoint,
} from '#/shared-test-modules/mock-handlers';

const INSTANCE = createProcessInstance({processInstanceKey: '2251799813856036', tenantId: 'tenant-a'});

function mockInstanceAuditLogs() {
	return mockQueryAuditLogsEndpoint({
		schema: z.object({
			filter: z.object({
				category: z.object({$neq: z.literal('ADMIN')}),
				processInstanceKey: z.literal(INSTANCE.processInstanceKey),
				operationType: z.object({$in: z.tuple([z.literal('CANCEL')])}),
			}),
		}),
		successResponse: HttpResponse.json(
			createQueryAuditLogsResponse({
				items: [
					createAuditLog({
						operationType: 'CANCEL',
						entityType: 'PROCESS_INSTANCE',
						processInstanceKey: INSTANCE.processInstanceKey,
					}),
				],
			}),
		),
		failureResponse: HttpResponse.json(createQueryAuditLogsResponse()),
	});
}

test.beforeEach(({network}) => {
	network.use(...processInstanceHeaderHandlers(INSTANCE), ...processInstanceDiagramHandlers());
});

test.describe('Process instance tabs', () => {
	test('should load more listeners from the next offset when scrolling to the end of the list', async ({
		network,
		operatePreviewProcessInstancePage,
	}) => {
		const job = (index: number) =>
			createListenerJob({jobKey: `${9000 + index}`, processInstanceKey: INSTANCE.processInstanceKey});
		const jobsPage = (items: ReturnType<typeof job>[]) =>
			HttpResponse.json(
				createPaginatedResponse({
					items,
					page: {totalItems: 51, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			);
		network.use(
			mockQueryJobsEndpoint({
				schema: z.object({page: z.object({limit: z.literal(50), from: z.literal(50)})}),
				successResponse: jobsPage([job(50)]),
				failureResponse: jobsPage(Array.from({length: 50}, (_, index) => job(index))),
			}),
		);

		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/listeners');
		await expect(operatePreviewProcessInstancePage.tab('Listeners')).toHaveAttribute('aria-selected', 'true');
		await operatePreviewProcessInstancePage.listenersList
			.getByRole('cell', {name: '9049', exact: true})
			.scrollIntoViewIfNeeded();

		await expect(
			operatePreviewProcessInstancePage.listenersList.getByRole('cell', {name: '9050', exact: true}),
		).toBeVisible();
	});

	test('should keep the input mappings banner closed after reloading the page', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		network.use(
			mockGetProcessDefinitionXmlEndpoint({
				successResponse: HttpResponse.text(
					BPMN_XML.replace(
						'<zeebe:userTask />',
						'<zeebe:userTask /><zeebe:ioMapping><zeebe:input source="=orderId" target="localOrderId" /></zeebe:ioMapping>',
					),
				),
			}),
		);
		const banner = page.getByText('Input mappings are defined while modelling the diagram.');

		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/input-mappings?elementId=task-1');

		await expect(operatePreviewProcessInstancePage.tab('Input Mappings')).toHaveAttribute('aria-selected', 'true');
		await expect(page.getByText('localOrderId')).toBeVisible();
		await expect(banner).toBeVisible();

		await page.getByRole('button', {name: 'Close', exact: true}).click();

		await expect(banner).toBeHidden();

		await page.reload();

		await expect(page.getByText('localOrderId')).toBeVisible();
		await expect(banner).toBeHidden();
	});

	test('should show the operations log on direct entry with the filter from the URL', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		network.use(mockInstanceAuditLogs());

		await operatePreviewProcessInstancePage.goto(
			INSTANCE.processInstanceKey,
			'/operations-log?tenantId=tenant-a&operationType=CANCEL',
		);

		await expect(operatePreviewProcessInstancePage.tab('Operations Log')).toHaveAttribute('aria-selected', 'true');
		await expect(
			operatePreviewProcessInstancePage.operationsLogTable.getByRole('cell', {name: 'Cancel', exact: true}),
		).toBeVisible();
		await expect(page).toHaveURL(/tenantId=tenant-a/);
	});

	test('should open the operations log from the tabs and keep the tenant in the URL', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		network.use(mockInstanceAuditLogs());
		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/variables?tenantId=tenant-a');
		await operatePreviewProcessInstancePage.tab('Operations Log').click();

		await expect(page).toHaveURL(
			new RegExp(`/operate/processes/${INSTANCE.processInstanceKey}/operations-log\\?.*tenantId=tenant-a`),
		);
		await expect(operatePreviewProcessInstancePage.tab('Operations Log')).toHaveAttribute('aria-selected', 'true');
		await expect(page.getByRole('heading', {name: 'No operations yet'})).toBeVisible();
	});

	test('should fall back from the hidden incidents tab to variables on direct entry and keep the tenant', async ({
		operatePreviewProcessInstancePage,
		page,
	}) => {
		await operatePreviewProcessInstancePage.goto(INSTANCE.processInstanceKey, '/incidents?tenantId=tenant-a');

		await expect(page).toHaveURL(`/operate/processes/${INSTANCE.processInstanceKey}/variables?tenantId=tenant-a`);
		await expect(operatePreviewProcessInstancePage.variablesTab).toHaveAttribute('aria-selected', 'true');
		await expect(operatePreviewProcessInstancePage.tabPanel).toBeVisible();
	});
});
