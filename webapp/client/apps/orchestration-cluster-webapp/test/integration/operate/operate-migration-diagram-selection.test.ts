/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {readFileSync} from 'node:fs';
import {test, expect} from '#/pw-modules/test-extend';
import {type Page} from '@playwright/test';
import {HttpResponse} from 'msw';
import {
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlByKeyEndpoint,
	mockQueryProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {defaultOperatePreviewProcessesHandlers} from './operate-preview-processes.handlers';
import type {OperateMigrationDiagram} from '#/pages/operate/OperateMigrationDiagram';

const MIGRATION_XML = readFileSync(new URL('../../fixtures/operate/migrationDiagram.bpmn', import.meta.url), 'utf8');
const INSTANCE_KEY = '2251799813685249';
const SEARCH = '?process=orderProcess&version=1&active=true';

test.use({handlers: [defaultOperatePreviewProcessesHandlers, {scope: 'test'}]});

test.beforeEach(async ({network}) => {
	network.use(
		mockQueryProcessDefinitionsEndpoint({
			successResponse: HttpResponse.json(
				createQueryProcessDefinitionsResponse({
					items: [
						createProcessDefinition({
							processDefinitionId: 'orderProcess',
							processDefinitionKey: 'source-key',
							name: 'Order process',
							version: 1,
						}),
						createProcessDefinition({
							processDefinitionId: 'orderProcess',
							processDefinitionKey: 'latest-key',
							name: 'Order process',
							version: 2,
						}),
					],
				}),
			),
		}),
		mockGetProcessDefinitionXmlByKeyEndpoint({
			xmlByKey: {'source-key': MIGRATION_XML, 'latest-key': MIGRATION_XML},
		}),
		mockGetProcessDefinitionStatisticsEndpoint({
			successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
		}),
	);
});

async function startMigration(page: Page) {
	await page.getByRole('button', {name: 'Migrate'}).click();
	await page.getByRole('dialog').getByRole('button', {name: 'Continue'}).click();
	await expect(page.getByText('Migration step 1 - mapping elements')).toBeVisible();
}

async function expectFlowColor(diagram: OperateMigrationDiagram, flowId: string, color: string) {
	await expect(diagram.line(flowId)).toHaveCSS('stroke', color);
	await expect(diagram.endMarker(flowId)).toHaveCSS('stroke', color);
	await expect(diagram.endMarker(flowId)).toHaveCSS('fill', color);
}

async function expectBentFlowHighlightFollowsSelection(
	select: (name: string) => Promise<void>,
	source: OperateMigrationDiagram,
	target: OperateMigrationDiagram,
) {
	const originalUserFlowColor = await source.lineStroke('Flow_user_join');
	const originalServiceFlowColor = await source.lineStroke('Flow_service_join');
	await expectFlowColor(source, 'Flow_user_join', originalUserFlowColor);
	await expectFlowColor(source, 'Flow_service_join', originalServiceFlowColor);

	await select('Flow_user_join');
	await expect(source.line('Flow_user_join')).not.toHaveCSS('stroke', originalUserFlowColor);
	const highlightedFlowColor = await source.lineStroke('Flow_user_join');

	for (const diagram of [source, target]) {
		await expectFlowColor(diagram, 'Flow_user_join', highlightedFlowColor);
		expect(await diagram.frameStroke('Flow_user_join')).toBeNull();
	}
	await expectFlowColor(source, 'Flow_service_join', originalServiceFlowColor);

	await select('Approve order');

	for (const diagram of [source, target]) {
		await expectFlowColor(diagram, 'Flow_user_join', originalUserFlowColor);
		await expect.poll(() => diagram.frameStroke('approveOrder')).toBe(highlightedFlowColor);
	}
}

async function expectHoverHighlightsLineOnly(diagram: OperateMigrationDiagram) {
	const originalServiceFlowColor = await diagram.lineStroke('Flow_service_join');
	const originalUserFlowColor = await diagram.lineStroke('Flow_user_join');
	await expectFlowColor(diagram, 'Flow_service_join', originalServiceFlowColor);
	await expectFlowColor(diagram, 'Flow_user_join', originalUserFlowColor);

	await diagram.hoverLine('Flow_service_join');
	await expect(diagram.line('Flow_service_join')).not.toHaveCSS('stroke', originalServiceFlowColor);
	const highlightedServiceFlowColor = await diagram.lineStroke('Flow_service_join');

	await expectFlowColor(diagram, 'Flow_service_join', highlightedServiceFlowColor);
	expect(await diagram.frameStroke('Flow_service_join')).toBeNull();
	await expectFlowColor(diagram, 'Flow_user_join', originalUserFlowColor);

	await diagram.movePointerAway();

	await expectFlowColor(diagram, 'Flow_service_join', originalServiceFlowColor);
}

test.describe('Carbon migration diagrams', () => {
	test('should highlight the line of a selected bent flow and of a hovered flow', async ({
		page,
		operateProcessesPage,
	}) => {
		const select = (name: string) => operateProcessesPage.migrationMappingCell(name).click();
		await operateProcessesPage.goto(SEARCH);
		await operateProcessesPage.instanceSelectionCell(INSTANCE_KEY).click();
		await startMigration(page);

		await expectBentFlowHighlightFollowsSelection(
			select,
			operateProcessesPage.migrationSourceDiagram,
			operateProcessesPage.migrationTargetDiagram,
		);
		await expectHoverHighlightsLineOnly(operateProcessesPage.migrationSourceDiagram);
	});
});

test.describe('DS migration diagrams', () => {
	test('should highlight the line of a selected bent flow and of a hovered flow', async ({
		page,
		operatePreviewProcessesPage,
	}) => {
		const select = (name: string) => operatePreviewProcessesPage.migrationMappingCell(name).click();
		await operatePreviewProcessesPage.goto(SEARCH);
		await operatePreviewProcessesPage.instancesTable
			.getByRole('checkbox', {name: `Select instance ${INSTANCE_KEY}`})
			.click();
		await startMigration(page);

		await expectBentFlowHighlightFollowsSelection(
			select,
			operatePreviewProcessesPage.migrationSourceDiagram,
			operatePreviewProcessesPage.migrationTargetDiagram,
		);
		await expectHoverHighlightsLineOnly(operatePreviewProcessesPage.migrationSourceDiagram);
	});

	test('should keep the keyboard focus indicator on a focused flow, also while hovered', async ({
		page,
		operatePreviewProcessesPage,
	}) => {
		const diagram = operatePreviewProcessesPage.migrationSourceDiagram;
		await operatePreviewProcessesPage.goto(SEARCH);
		await operatePreviewProcessesPage.instancesTable
			.getByRole('checkbox', {name: `Select instance ${INSTANCE_KEY}`})
			.click();
		await startMigration(page);
		await operatePreviewProcessesPage.migrationMappingCell('Flow_user_join').click();
		await expect(diagram.element('Flow_user_join')).toHaveAttribute('aria-pressed', 'true');

		await diagram.poweredByLink.press('Shift+Tab');

		await expect(diagram.element('Flow_user_join')).toBeFocused();
		await expect.poll(() => diagram.frameStroke('Flow_user_join')).not.toBeNull();

		await diagram.hoverLine('Flow_user_join');

		await expect(diagram.element('Flow_user_join')).toBeFocused();
		await expect.poll(() => diagram.frameStroke('Flow_user_join')).not.toBeNull();
	});
});
