/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {test, expect} from '#/pw-modules/test-extend';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {
	mockCurrentUserEndpoint,
	mockLicenseEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockSystemConfigurationEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {createAuditLog, createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';

const PAGE_SIZE = 50;
const TENANT_A = '<tenant-A>';
const TENANT_B = '<tenant-B>';
const INVOICE_A = createProcessDefinition({
	name: 'Invoice A',
	processDefinitionId: 'invoice',
	processDefinitionKey: 'key-A-1',
	tenantId: TENANT_A,
	version: 1,
});
const INVOICE_B = createProcessDefinition({
	name: 'Invoice B',
	processDefinitionId: 'invoice',
	processDefinitionKey: 'key-B-2',
	tenantId: TENANT_B,
	version: 2,
});
const SHIPMENT_B = createProcessDefinition({
	name: 'Shipment B',
	processDefinitionId: 'shipment',
	processDefinitionKey: 'key-B-5',
	tenantId: TENANT_B,
	version: 5,
});

function mockMultiTenancy() {
	return [
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(
				createCurrentUser({
					authorizedComponents: ['operate'],
					tenants: [
						{tenantId: TENANT_A, name: 'Tenant A', description: null},
						{tenantId: TENANT_B, name: 'Tenant B', description: null},
					],
				}),
			),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(
				createSystemConfiguration({
					components: {active: ['operate']},
					deployment: {
						isMultiTenancyEnabled: true,
						isTenantsApiEnabled: true,
						isWaitStatesEnabled: true,
						maxRequestSize: 0,
					},
				}),
			),
		}),
	];
}

test.beforeEach(({network}) => {
	network.use(
		mockCurrentUserEndpoint({
			successResponse: HttpResponse.json(createCurrentUser({authorizedComponents: ['operate']})),
		}),
		mockSystemConfigurationEndpoint({
			successResponse: HttpResponse.json(createSystemConfiguration({components: {active: ['operate']}})),
		}),
		mockLicenseEndpoint({successResponse: HttpResponse.json(createLicense())}),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 1})],
				}),
			),
		}),
		mockQueryDecisionDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryDecisionDefinitionsResponse({
					items: [createDecisionDefinition({decisionDefinitionKey: '888', name: 'Invoice Decision'})],
				}),
			),
		}),
		mockQueryAuditLogsEndpoint({
			successResponse: HttpResponse.json(
				createQueryAuditLogsResponse({
					items: [
						createAuditLog({
							auditLogKey: '1',
							entityType: 'PROCESS_INSTANCE',
							entityKey: '42',
							processInstanceKey: '42',
						}),
						createAuditLog({
							auditLogKey: 'decision-log',
							entityKey: '888',
							entityType: 'DECISION',
							operationType: 'EVALUATE',
							decisionDefinitionKey: '888',
						}),
					],
				}),
			),
		}),
	);
});

test('should render the audit logs', async ({page, operateOperationsLogPage}) => {
	await operateOperationsLogPage.goto();

	await expect(operateOperationsLogPage.heading).toBeAttached();
	await expect(page).toHaveTitle('Operate: Operations Log');
	await expect(operateOperationsLogPage.table).toBeVisible();
	await expect(page.getByText('Invoice Decision')).toBeVisible();
	await expect(page.getByRole('heading', {name: 'Operations Log - 2 results'})).toBeVisible();
});

test('should keep the actor filter after reload', async ({page, operateOperationsLogPage}) => {
	await operateOperationsLogPage.goto();
	await operateOperationsLogPage.actorFilter.fill('demo');

	await expect(page).toHaveURL(/[?&]actorId=demo(&|$)/);
	await page.reload();

	await expect(operateOperationsLogPage.actorFilter).toHaveValue('demo');
});

test('should keep tenant, process, and version filters through back, forward, and reload', async ({
	network,
	page,
	operateOperationsLogPage,
}) => {
	network.use(
		...mockMultiTenancy(),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [INVOICE_A, INVOICE_B, SHIPMENT_B],
				}),
			),
		}),
		mockQueryAuditLogsEndpoint({
			successResponse: HttpResponse.json(createQueryAuditLogsResponse()),
		}),
	);

	await operateOperationsLogPage.goto(
		'?tenantId=%3Ctenant-B%3E&processDefinitionId=invoice&processDefinitionVersion=2',
	);
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.tenantFilter, 'Tenant B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.processFilter, 'Invoice B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, '2');
	await expect(page).toHaveURL(/tenantId=%3Ctenant-B%3E/);

	await operateOperationsLogPage.goto('?tenantId=%3Ctenant-B%3E&process=shipment&version=5');

	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.processFilter, 'Shipment B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, '5');

	await page.goBack();
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.tenantFilter, 'Tenant B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.processFilter, 'Invoice B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, '2');

	await page.goForward();
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.tenantFilter, 'Tenant B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.processFilter, 'Shipment B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, '5');

	await page.reload();
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.tenantFilter, 'Tenant B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.processFilter, 'Shipment B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, '5');
});

test('should keep all versions and actor filter after reload from a legacy URL', async ({
	network,
	page,
	operateOperationsLogPage,
}) => {
	network.use(
		...mockMultiTenancy(),
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [INVOICE_A, INVOICE_B],
				}),
			),
		}),
		mockQueryAuditLogsEndpoint({
			successResponse: HttpResponse.json(createQueryAuditLogsResponse()),
		}),
	);

	await operateOperationsLogPage.goto(
		'?tenantId=%3Ctenant-B%3E&processDefinitionId=invoice&processDefinitionVersion=all',
	);
	await operateOperationsLogPage.actorFilter.fill('demo');
	await expect(page).toHaveURL(/[?&]actorId=demo(&|$)/);
	await page.reload();

	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.tenantFilter, 'Tenant B');
	await operateOperationsLogPage.expectFilterValue(operateOperationsLogPage.versionFilter, 'All versions');
	await expect(operateOperationsLogPage.actorFilter).toHaveValue('demo');
});

test('should keep keyboard focus on a row control across the background refresh', async ({
	network,
	page,
	operateOperationsLogPage,
}) => {
	await page.clock.install();
	await operateOperationsLogPage.goto();
	await expect(operateOperationsLogPage.table).toBeVisible();
	await operateOperationsLogPage.focusFirstOpenDetails();
	const openDetails = page.getByRole('button', {name: 'Open details'}).first();
	await expect(openDetails).toBeFocused();

	network.use(
		mockQueryAuditLogsEndpoint({
			successResponse: HttpResponse.json(
				createQueryAuditLogsResponse({
					items: [
						createAuditLog({
							auditLogKey: '1',
							entityType: 'PROCESS_INSTANCE',
							entityKey: '42',
							processInstanceKey: '42',
						}),
						createAuditLog({
							auditLogKey: 'new-log',
							entityType: 'PROCESS_INSTANCE',
							entityKey: '77',
							processInstanceKey: '77',
						}),
					],
				}),
			),
		}),
	);
	await page.clock.runFor(5000);
	await expect(page.getByRole('link', {name: 'View process instance 77'}).first()).toBeVisible();

	await expect(openDetails).toBeFocused();
});

test('should load the next page when scrolling to the end of the list', async ({
	network,
	page,
	operateOperationsLogPage,
}) => {
	const processInstanceLog = (index: number) =>
		createAuditLog({
			auditLogKey: `log-${index}`,
			entityType: 'PROCESS_INSTANCE',
			entityKey: `${index}`,
			processInstanceKey: `${index}`,
		});
	network.use(
		mockQueryAuditLogsEndpoint({
			schema: z.object({page: z.object({from: z.literal(PAGE_SIZE)})}),
			successResponse: HttpResponse.json(
				createQueryAuditLogsResponse({items: [processInstanceLog(PAGE_SIZE)], page: {totalItems: PAGE_SIZE + 1}}),
			),
			failureResponse: HttpResponse.json(
				createQueryAuditLogsResponse({
					items: Array.from({length: PAGE_SIZE}, (_, index) => processInstanceLog(index)),
					page: {totalItems: PAGE_SIZE + 1},
				}),
			),
		}),
	);

	await operateOperationsLogPage.goto();
	await page.getByRole('link', {name: 'View process instance 49'}).first().scrollIntoViewIfNeeded();

	await expect(page.getByRole('link', {name: 'View process instance 50'}).first()).toBeVisible();
});
