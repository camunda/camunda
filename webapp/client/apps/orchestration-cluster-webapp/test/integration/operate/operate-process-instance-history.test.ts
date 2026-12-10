/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse, http} from 'msw';
import {queryElementInstancesRequestBodySchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {test, expect} from '#/pw-modules/test-extend';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryElementInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';

test.describe('Instance history', () => {
	test('should preserve legacy history bookmarks and their tenant and element selection', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813756081', state: 'COMPLETED'});
		const element = createElementInstance({
			elementInstanceKey: '2251799813756082',
			processInstanceKey: instance.processInstanceKey,
			elementId: 'task-1',
			elementName: 'Review invoice',
			state: 'COMPLETED',
		});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([element])),
			}),
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(element)}),
		);

		await operatePreviewProcessInstancePage.goto(
			instance.processInstanceKey,
			`/instance-history?tenantId=tenant-a&elementId=task-1&elementInstanceKey=${element.elementInstanceKey}`,
		);

		await expect(page).toHaveURL(new RegExp(`/operate/processes/${instance.processInstanceKey}/history\\?`));
		expect(new URL(page.url()).searchParams.get('tenantId')).toBe('tenant-a');
		expect(new URL(page.url()).searchParams.get('elementId')).toBe('task-1');
		expect(new URL(page.url()).searchParams.get('elementInstanceKey')).toBe(JSON.stringify(element.elementInstanceKey));
	});

	test('should restore the element and tenant from a legacy process instance bookmark', async ({network, page}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813756091', state: 'COMPLETED'});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());

		await page.goto(`/operate/processes/${instance.processInstanceKey}?flowNodeId=task-1&tenant=tenant-a#diagram`);

		await expect(page).toHaveURL(new RegExp(`/operate/processes/${instance.processInstanceKey}/\\w+\\?`));
		const {searchParams, hash} = new URL(page.url());
		expect(searchParams.get('elementId')).toBe('task-1');
		expect(searchParams.get('tenantId')).toBe('tenant-a');
		expect(searchParams.get('flowNodeId')).toBeNull();
		expect(hash).toBe('#diagram');
	});

	test('should select a history instance from a direct tenant URL and clear only the selection from the root', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({
			processInstanceKey: '2251799813756031',
			state: 'COMPLETED',
			tenantId: 'tenant-a',
		});
		const element = createElementInstance({
			elementInstanceKey: '2251799813756032',
			processInstanceKey: instance.processInstanceKey,
			elementId: 'task-1',
			elementName: 'Review invoice',
			state: 'COMPLETED',
		});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([element])),
			}),
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(element)}),
		);

		await operatePreviewProcessInstancePage.goto(instance.processInstanceKey, '/variables?tenantId=tenant-a');
		await operatePreviewProcessInstancePage.historyItem('Review invoice').click();

		await expect(page).toHaveURL(new RegExp(`/details\\?.*elementInstanceKey=%22${element.elementInstanceKey}%22`));
		expect(new URL(page.url()).searchParams.get('tenantId')).toBe('tenant-a');

		await page.reload();

		await expect(operatePreviewProcessInstancePage.historyItem('Review invoice')).toHaveAttribute(
			'aria-selected',
			'true',
		);

		await operatePreviewProcessInstancePage.historyRootItem('My Process').click();

		await expect(page).toHaveURL(`/operate/processes/${instance.processInstanceKey}/variables?tenantId=tenant-a`);
	});

	test('should navigate and expand the history with the keyboard without changing the selection on focus', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813851000', state: 'COMPLETED'});
		const subprocess = createElementInstance({
			processInstanceKey: instance.processInstanceKey,
			elementInstanceKey: '2251799813851001',
			elementId: 'subprocess',
			elementName: 'Subprocess',
			type: 'SUB_PROCESS',
			state: 'COMPLETED',
		});
		const leaf = createElementInstance({
			processInstanceKey: instance.processInstanceKey,
			elementInstanceKey: '2251799813851002',
			elementId: 'leaf',
			elementName: 'Leaf',
			state: 'COMPLETED',
		});
		const nested = createElementInstance({
			processInstanceKey: instance.processInstanceKey,
			elementInstanceKey: '2251799813851003',
			elementId: 'nested',
			elementName: 'Nested',
			state: 'COMPLETED',
		});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockGetProcessDefinitionXmlEndpoint({
				successResponse: HttpResponse.text(
					'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="my-process"><subProcess id="subprocess"><userTask id="nested"/></subProcess><userTask id="leaf"/></process></definitions>',
				),
			}),
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(leaf)}),
			http.post('*/v2/element-instances/search', async ({request}) => {
				const body = queryElementInstancesRequestBodySchema.parse(await request.json());
				return HttpResponse.json(
					createQueryElementInstancesResponse(
						body.filter?.elementInstanceScopeKey === subprocess.elementInstanceKey ? [nested] : [subprocess, leaf],
					),
				);
			}),
		);

		await operatePreviewProcessInstancePage.goto(instance.processInstanceKey, '/variables');
		const root = operatePreviewProcessInstancePage.historyItem('My Process');
		const sub = operatePreviewProcessInstancePage.historyItem('Subprocess');
		const leafItem = operatePreviewProcessInstancePage.historyItem('Leaf');
		await expect(leafItem).toBeVisible();
		await root.focus();

		await page.keyboard.press('ArrowDown');

		await expect(sub).toBeFocused();

		await page.keyboard.press('ArrowRight');

		await expect(sub).toHaveAttribute('aria-expanded', 'true');
		await expect(operatePreviewProcessInstancePage.historyItem('Nested')).toBeVisible();

		await page.keyboard.press('ArrowLeft');

		await expect(sub).toHaveAttribute('aria-expanded', 'false');

		await page.keyboard.press('End');

		await expect(leafItem).toBeFocused();
		await expect(page).toHaveURL(`/operate/processes/${instance.processInstanceKey}/variables`);

		await page.keyboard.press('Enter');

		await expect(leafItem).toHaveAttribute('aria-selected', 'true');
		await expect(page).toHaveURL(new RegExp(`/details\\?.*elementInstanceKey=%22${leaf.elementInstanceKey}%22`));
	});

	test('should keep the selection across the narrow history tab and restore the split on a wide viewport', async ({
		network,
		operatePreviewProcessInstancePage,
		page,
	}) => {
		const instance = createProcessInstance({processInstanceKey: '2251799813756041', state: 'COMPLETED'});
		const element = createElementInstance({
			elementInstanceKey: '2251799813756042',
			processInstanceKey: instance.processInstanceKey,
			elementId: 'task-1',
			elementName: 'Review invoice',
			state: 'COMPLETED',
		});
		network.use(...processInstanceHeaderHandlers(instance), ...processInstanceDiagramHandlers());
		network.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([element])),
			}),
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(element)}),
		);
		await page.setViewportSize({width: 800, height: 768});

		await operatePreviewProcessInstancePage.goto(
			instance.processInstanceKey,
			`/history?elementId=task-1&elementInstanceKey=${element.elementInstanceKey}`,
		);

		await expect(operatePreviewProcessInstancePage.historyTree).toBeVisible();

		await operatePreviewProcessInstancePage.variablesTab.click();

		await expect(operatePreviewProcessInstancePage.historyTree).toBeHidden();
		expect(new URL(page.url()).searchParams.get('elementInstanceKey')).toBe(JSON.stringify(element.elementInstanceKey));

		await page.setViewportSize({width: 1920, height: 1080});

		await expect(operatePreviewProcessInstancePage.historyItem('Review invoice')).toHaveAttribute(
			'aria-selected',
			'true',
		);
	});
});
