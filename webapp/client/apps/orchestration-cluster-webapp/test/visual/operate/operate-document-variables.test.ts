/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {readFileSync} from 'node:fs';
import {HttpResponse} from 'msw';
import type {DocumentReference} from '@camunda/camunda-api-zod-schemas/8.11';
import {test, expect} from '#/pw-modules/test-extend';
import {
	mockGetDocumentEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {createProcessDefinitionStatistic} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {processInstanceDiagramHandlers} from '#/shared-test-modules/process-instance-diagram-handlers';
import {movePointerAwayFromNavigation} from './movePointerAwayFromNavigation';

const PROCESS_INSTANCE_KEY = '2251799813790427';

const JSON_DOCUMENT = JSON.stringify({
	hello: 'world',
	foo: 'bar',
	ice_cream: ['vanilla', 'chocolate', 'strawberry'],
	user: {name: 'John Doe', age: 30, email: 'johndoe@example.com'},
});

const IMAGE_DOCUMENT = readFileSync(new URL('../../fixtures/operate/test_image.png', import.meta.url));

const PDF_DOCUMENT = '%PDF-1.4\n%%EOF';

const JSON_REFERENCE = createDocumentReference({
	documentId: '3f34f325-143e-4e25-9be2-56195c8fd07b',
	contentHash: 'c74786d7b2a4f02000529fe14291e9e11d7a13e4da8fe42d6f56241ca2bdf974',
	metadata: {contentType: 'application/json', fileName: 'test_json.json', size: 187},
});

const PDF_REFERENCE = createDocumentReference({
	documentId: 'ff787145-b82d-4ce4-bbc4-22c44f2201b8',
	contentHash: '848eaa0a3565d0bc72f5d82adc229b073fa971f65a78e1010879fe5ca7cbda96',
	metadata: {contentType: 'application/pdf', fileName: 'test_document.pdf', size: 25894},
});

const IMAGE_REFERENCE = createDocumentReference({
	documentId: 'b6c19c47-e241-4e3a-9726-23aa7ca053ed',
	contentHash: '39920693ce70e3ac2dc85d8d2643afff54e153a874f18a30aa080fcabf85f572',
	metadata: {contentType: 'image/png', fileName: 'test_image.png', size: 33906},
});

const EXPIRED_REFERENCE = createDocumentReference({
	...JSON_REFERENCE,
	metadata: {...JSON_REFERENCE.metadata, fileName: 'expired_json.json', expiresAt: '2000-01-01T00:00:00.000Z'},
});

function documentVariable(name: string, variableKey: string, references: DocumentReference[]) {
	return createVariable({
		name,
		variableKey,
		value: JSON.stringify(references),
		scopeKey: PROCESS_INSTANCE_KEY,
		processInstanceKey: PROCESS_INSTANCE_KEY,
		rootProcessInstanceKey: PROCESS_INSTANCE_KEY,
	});
}

const VARIABLES = [
	documentVariable('expired_doc', '2251799813802006', [EXPIRED_REFERENCE]),
	documentVariable('image_doc', '2251799813790879', [IMAGE_REFERENCE]),
	documentVariable('json_doc', '2251799813790883', [JSON_REFERENCE]),
	documentVariable('multiple_docs', '2251799813790889', [
		JSON_REFERENCE,
		PDF_REFERENCE,
		IMAGE_REFERENCE,
		EXPIRED_REFERENCE,
	]),
	documentVariable('pdf_doc', '2251799813790881', [PDF_REFERENCE]),
	{
		...documentVariable('truncated_docs', '2251799813790962', []),
		value: JSON.stringify(
			Array.from({length: 8}).flatMap(() => [JSON_REFERENCE, PDF_REFERENCE, IMAGE_REFERENCE]),
		).slice(0, 7500),
		isTruncated: true,
	},
];

test.use({enableOperateDesignSystem: false});

test.beforeEach(async ({network, operatePreviewProcessInstancePage, page}) => {
	network.use(
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([
					createElementInstance({
						elementId: 'start_event',
						elementInstanceKey: '2251799813790429',
						elementName: 'start_event',
						type: 'START_EVENT',
						state: 'COMPLETED',
					}),
					createElementInstance({
						elementId: 'task-1',
						elementInstanceKey: '2251799813790431',
						elementName: 'View Documents',
						type: 'USER_TASK',
						state: 'ACTIVE',
					}),
				]),
			),
		}),
		mockQueryVariablesEndpoint({
			successResponse: HttpResponse.json(createPaginatedResponse({items: VARIABLES})),
		}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [
					createProcessDefinitionStatistic({elementId: 'start_event', completed: 1}),
					createProcessDefinitionStatistic({elementId: 'task-1', active: 1}),
				],
			}),
		}),
		...processInstanceDiagramHandlers(),
		...processInstanceHeaderHandlers(
			createProcessInstance({
				processInstanceKey: PROCESS_INSTANCE_KEY,
				processDefinitionName: 'View Documents',
				startDate: '2026-06-08T12:47:13.885Z',
			}),
		),
	);
	await page.addInitScript(() =>
		localStorage.setItem('operate.panelStates', JSON.stringify({'process-detail-vertical-panel': [30, 70]})),
	);

	await operatePreviewProcessInstancePage.goto(PROCESS_INSTANCE_KEY, '/variables');

	await expect(operatePreviewProcessInstancePage.stateOverlay('Active: 1')).toBeVisible();
	await expect(operatePreviewProcessInstancePage.variableByName('truncated_docs')).toContainText('20+ documents');
	const resetDiagramZoom = page.getByRole('button', {name: 'Reset diagram zoom'});
	await resetDiagramZoom.click();
	await resetDiagramZoom.blur();
	await expect(operatePreviewProcessInstancePage.stateOverlay('Active: 1')).toBeVisible();
});

test('should match the variables panel with document references snapshot', async ({page}) => {
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the document list modal snapshot', async ({operatePreviewProcessInstancePage, page}) => {
	await operatePreviewProcessInstancePage
		.variableByName('multiple_docs')
		.getByRole('button', {name: 'View documents'})
		.click();

	const dialog = operatePreviewProcessInstancePage.dialog('4 documents in multiple_docs');
	await expect(dialog.getByRole('listitem', {name: 'expired_json.json'})).toBeVisible();
	await expect(dialog.locator('..')).toHaveCSS('opacity', '1');
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the JSON preview snapshot', async ({network, operatePreviewProcessInstancePage, page}) => {
	network.use(
		mockGetDocumentEndpoint({
			successResponse: new HttpResponse(JSON_DOCUMENT, {headers: {'Content-Type': 'application/json'}}),
		}),
	);

	await operatePreviewProcessInstancePage.variableByName('json_doc').getByRole('button', {name: 'Preview'}).click();

	const dialog = operatePreviewProcessInstancePage.dialog('Preview: test_json.json');
	await expect(dialog.getByText('johndoe@example.com')).toBeVisible();
	await expect(dialog.locator('..')).toHaveCSS('opacity', '1');
	await dialog.getByRole('textbox').evaluate((element) => element.blur());
	await page.addStyleTag({
		content:
			'.monaco-editor .cursors-layer, .monaco-editor .scrollbar, .monaco-editor .decorationsOverviewRuler {visibility: hidden;}',
	});
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the JSON preview error state snapshot', async ({
	network,
	operatePreviewProcessInstancePage,
	page,
}) => {
	network.use(mockGetDocumentEndpoint({successResponse: new HttpResponse(null, {status: 500})}));

	await operatePreviewProcessInstancePage.variableByName('json_doc').getByRole('button', {name: 'Preview'}).click();

	const dialog = operatePreviewProcessInstancePage.dialog('Preview: test_json.json');
	await expect(dialog.getByText('Failed to load JSON preview for "test_json.json".')).toBeVisible({timeout: 20_000});
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the image preview snapshot', async ({network, operatePreviewProcessInstancePage, page}) => {
	network.use(
		mockGetDocumentEndpoint({
			successResponse: new HttpResponse(IMAGE_DOCUMENT, {headers: {'Content-Type': 'image/png'}}),
		}),
	);

	await operatePreviewProcessInstancePage.variableByName('image_doc').getByRole('button', {name: 'Preview'}).click();

	const dialog = operatePreviewProcessInstancePage.dialog('Preview: test_image.png');
	await expect(dialog.getByRole('img', {name: 'test_image.png'})).toHaveJSProperty('complete', true);
	await expect(dialog.locator('..')).toHaveCSS('opacity', '1');
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should match the image preview error state snapshot', async ({
	network,
	operatePreviewProcessInstancePage,
	page,
}) => {
	network.use(mockGetDocumentEndpoint({successResponse: new HttpResponse(null, {status: 500})}));

	await operatePreviewProcessInstancePage.variableByName('image_doc').getByRole('button', {name: 'Preview'}).click();

	const dialog = operatePreviewProcessInstancePage.dialog('Preview: test_image.png');
	await expect(dialog.getByText('Failed to load image preview for "test_image.png".')).toBeVisible();
	await expect(dialog.locator('..')).toHaveCSS('opacity', '1');
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});

test('should show the PDF preview', async ({network, operatePreviewProcessInstancePage}) => {
	network.use(
		mockGetDocumentEndpoint({
			successResponse: new HttpResponse(PDF_DOCUMENT, {headers: {'Content-Type': 'application/pdf'}}),
		}),
	);

	await operatePreviewProcessInstancePage.variableByName('pdf_doc').getByRole('button', {name: 'Preview'}).click();

	const preview = operatePreviewProcessInstancePage
		.dialog('Preview: test_document.pdf')
		.getByTitle('test_document.pdf');
	await expect(preview).toBeVisible();
	await expect(preview).toHaveAttribute('src', /^blob:/);
});

test('should match the document download snapshot', async ({network, operatePreviewProcessInstancePage, page}) => {
	network.use(
		mockGetDocumentEndpoint({
			successResponse: new HttpResponse('document contents', {headers: {'Content-Type': 'application/pdf'}}),
		}),
	);

	const downloadPromise = page.waitForEvent('download');
	await operatePreviewProcessInstancePage.variableByName('pdf_doc').getByRole('link', {name: 'Download'}).click();
	const download = await downloadPromise;

	expect(await download.failure()).toBeNull();
	expect(download.suggestedFilename()).toBe('test_document.pdf');
	await movePointerAwayFromNavigation(page);
	await expect(page).toHaveScreenshot();
});
