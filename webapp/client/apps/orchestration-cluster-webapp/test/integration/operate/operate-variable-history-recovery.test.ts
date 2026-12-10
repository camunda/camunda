/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {readFileSync} from 'node:fs';
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {HttpResponse, http} from 'msw';
import {z} from 'zod';
import {test, expect} from '#/pw-modules/test-extend';
import {expectAfterRetries} from '#/pw-modules/expect-after-retries';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {createElementInstance} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetVariableEndpoint,
	mockGetVariableHistoryItemEndpoint,
	mockQueryVariableHistoryEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	PROCESS_INSTANCE_ID,
	processInstancePanelErrorBaseHandlers,
} from '../../fixtures/operate/processInstancePanelErrors';

const variable = createVariable({
	variableKey: '9001',
	name: 'order',
	value: '"paid"',
	scopeKey: PROCESS_INSTANCE_ID,
	processInstanceKey: PROCESS_INSTANCE_ID,
});
const created: VariableHistoryItem = {
	variableHistoryItemKey: '41',
	variableKey: variable.variableKey,
	name: variable.name,
	scopeKey: PROCESS_INSTANCE_ID,
	elementInstanceKey: null,
	elementId: null,
	processInstanceKey: PROCESS_INSTANCE_ID,
	rootProcessInstanceKey: null,
	processDefinitionKey: '2251799813685279',
	processDefinitionId: 'my-process',
	tenantId: '<default>',
	timestamp: '2026-01-15T10:00:00Z',
	operationType: 'CREATE',
	variableOperationType: 'PROCESS_INSTANCE_CREATION',
	actorType: 'USER',
	actorId: 'demo',
	agentElementId: null,
	value: '"new"',
	isTruncated: false,
};
const updated: VariableHistoryItem = {
	...created,
	variableHistoryItemKey: '42',
	timestamp: '2026-01-16T10:00:00Z',
	operationType: 'UPDATE',
	variableOperationType: 'API',
	value: '"paid…',
	isTruncated: true,
};
const firstReviewUpdate: VariableHistoryItem = {
	...updated,
	variableHistoryItemKey: '43',
	timestamp: '2026-01-15T12:00:00Z',
	elementId: 'review-task',
	elementInstanceKey: '2251799813685392',
	value: '"created"',
	isTruncated: false,
};
const approveUpdate: VariableHistoryItem = {
	...updated,
	variableHistoryItemKey: '44',
	timestamp: '2026-01-15T13:00:00Z',
	elementId: 'approve-task',
	elementInstanceKey: '2251799813685397',
	value: '"approved"',
	isTruncated: false,
};
const reviewUpdate: VariableHistoryItem = {
	...updated,
	variableHistoryItemKey: '45',
	timestamp: '2026-01-15T14:00:00Z',
	elementId: 'review-task',
	elementInstanceKey: '2251799813685392',
	value: '"reviewed"',
	isTruncated: false,
};
const collapsedSubprocessXml = readFileSync(
	new URL('../../fixtures/operate/collapsedSubprocess.bpmn', import.meta.url),
	'utf8',
);
const collapsedSubprocessUpdate: VariableHistoryItem = {
	...updated,
	variableHistoryItemKey: '46',
	timestamp: '2026-01-15T15:00:00Z',
	elementId: 'Activity_04hk2q7',
	elementInstanceKey: '900111',
	value: '"checked"',
	isTruncated: false,
};
const collapsedSubprocessElementInstance = createElementInstance({
	elementId: 'Activity_04hk2q7',
	elementName: 'fill form',
	elementInstanceKey: collapsedSubprocessUpdate.elementInstanceKey ?? '900111',
	state: 'COMPLETED',
});

function historyPage(items: VariableHistoryItem[], totalItems = items.length, endCursor: string | null = null) {
	return mockQueryVariableHistoryEndpoint({
		successResponse: HttpResponse.json(
			createPaginatedResponse({items, page: {totalItems, endCursor, startCursor: null, hasMoreTotalItems: false}}),
		),
	});
}

for (const [view, documentsRole, selectedAttribute] of [
	['Carbon', 'button', 'aria-pressed'],
	['Design System', 'radio', 'aria-checked'],
] as const) {
	const historyTest = test.extend<{openVariables: (query?: string) => Promise<void>; openHistory: () => Promise<void>}>(
		{
			openVariables: async ({operateProcessInstancePage, operatePreviewProcessInstancePage}, use) => {
				const instancePage = view === 'Carbon' ? operateProcessInstancePage : operatePreviewProcessInstancePage;
				await use(async (query = '') => {
					await instancePage.goto(PROCESS_INSTANCE_ID, `/variables${query}`);
				});
			},
			openHistory: async ({openVariables}, use) => {
				await use(() => openVariables(`?enableVariableHistory=true&variableHistory=${variable.variableKey}`));
			},
		},
	);

	historyTest.describe(`${view} variable history recovery`, () => {
		historyTest.use({handlers: [processInstancePanelErrorBaseHandlers, {scope: 'test'}]});
		historyTest.beforeEach(({network}) => {
			network.use(
				mockGetProcessInstanceEndpoint({
					successResponse: HttpResponse.json(createProcessInstance({state: 'COMPLETED'})),
				}),
				mockQueryVariablesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse({items: [variable]}))}),
				mockGetVariableEndpoint({successResponse: HttpResponse.json(variable)}),
				historyPage([updated, created]),
			);
		});

		historyTest(
			'should return from history to the filtered document and its history button',
			async ({network, openVariables, page}) => {
				const document = {...variable, value: JSON.stringify(createDocumentReference())};
				network.use(
					mockQueryVariablesEndpoint({
						schema: z.object({filter: z.object({name: z.object({$like: z.literal('*ord*')})})}),
						successResponse: HttpResponse.json(createPaginatedResponse({items: [document]})),
						failureResponse: HttpResponse.json(createPaginatedResponse({items: [createVariable({name: 'amount'})]})),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(document)}),
				);
				const search = page.getByRole('searchbox', {name: 'Search variables by name'});
				const documents = page.getByRole(documentsRole, {name: 'Documents', exact: true});
				const history = page.getByRole('button', {name: 'View history of order'});
				const heading = page.getByRole('heading', {name: 'History of order'});

				await openVariables();
				await search.fill('ord');
				await expect(page.getByText('order', {exact: true})).toBeVisible();
				await expect(history).toBeHidden();

				await openVariables('?enableVariableHistory=true');
				await search.fill('ord');
				await documents.click();
				await history.click();
				await expect(heading).toBeFocused();
				await expect(page).toHaveURL(/[?&]variableHistory=/);
				await page.getByRole('button', {name: 'Back to variables'}).click();

				await expect(history).toBeFocused();
				await expect(search).toHaveValue('ord');
				await expect(documents).toHaveAttribute(selectedAttribute, 'true');
				await expect(page).not.toHaveURL(/[?&]variableHistory=/);
				await page.goBack();
				await expect(heading).toBeFocused();
			},
		);

		historyTest(
			'should preserve filters and trigger focus after applying and removing an element filter from history',
			async ({network, openVariables, page}) => {
				await page.clock.install();
				const document = {...variable, value: JSON.stringify(createDocumentReference())};
				let selectedFilterRequestCount = 0;
				network.use(
					mockQueryVariablesEndpoint({
						successResponse: HttpResponse.json(createPaginatedResponse({items: [document]})),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(document)}),
					mockGetProcessDefinitionXmlEndpoint({
						successResponse: HttpResponse.text(
							'<definitions xmlns="http://www.omg.org/spec/BPMN/20100524/MODEL"><process id="my-process"><userTask id="review-task"/><userTask id="approve-task"/></process></definitions>',
						),
					}),
					http.post('*/v2/variables/history/search', async ({request}) => {
						const payload = (await request.json()) as {
							filter?: {variableKey?: string; elementId?: string; elementInstanceKey?: string};
						};
						if (
							payload.filter?.variableKey === variable.variableKey &&
							payload.filter?.elementInstanceKey === reviewUpdate.elementInstanceKey
						) {
							selectedFilterRequestCount++;
							if (selectedFilterRequestCount <= 4) {
								return new HttpResponse(null, {status: 500});
							}
							return HttpResponse.json(
								createPaginatedResponse({
									items: [reviewUpdate, firstReviewUpdate],
									page: {totalItems: 2, endCursor: null, startCursor: null, hasMoreTotalItems: false},
								}),
							);
						}
						return HttpResponse.json(
							createPaginatedResponse({
								items: [reviewUpdate, approveUpdate, created],
								page: {totalItems: 3, endCursor: null, startCursor: null, hasMoreTotalItems: false},
							}),
						);
					}),
					mockGetElementInstanceEndpoint({
						successResponse: new HttpResponse(null, {status: 500}),
					}),
				);
				const search = page.getByRole('searchbox', {name: 'Search variables by name'});
				const documents = page.getByRole(documentsRole, {name: 'Documents', exact: true});
				const history = page.getByRole('button', {name: 'View history of order'});

				await openVariables('?enableVariableHistory=true');
				await search.fill('ord');
				await documents.click();
				await history.click();
				await page.getByRole('button', {name: 'review-task'}).click();
				await page.getByRole('button', {name: 'Show only changes at review-task'}).click();
				await expectAfterRetries(page, page.getByRole('button', {name: 'Try again'}));
				await page.getByRole('button', {name: 'Try again'}).click();
				const removeFilter = page.getByRole('button', {name: /Remove filter:/});
				await expect(removeFilter).toBeVisible();
				await removeFilter.click();
				await expect(page.getByRole('button', {name: /Remove filter:/})).toHaveCount(0);
				await expect(page.getByRole('button', {name: 'View history of order'})).toHaveCount(0);
				await page.getByRole('button', {name: 'Back to variables'}).click();

				await expect(history).toBeFocused();
				await expect(search).toHaveValue('ord');
				await expect(documents).toHaveAttribute(selectedAttribute, 'true');
			},
		);

		historyTest(
			'should preview collapsed subprocess history rows and restore the originating plane on back',
			async ({network, openVariables, page}) => {
				network.use(
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json(collapsedSubprocessElementInstance),
					}),
					historyPage([
						collapsedSubprocessUpdate,
						{...updated, elementId: 'subProcess_endEvent', elementInstanceKey: '900112'},
						created,
					]),
				);
				const historyButton = page.getByRole('button', {name: 'View history of order'});
				const historyTable = page.getByRole('table', {name: 'Changes of order'});
				const historyElementButton = historyTable.getByRole('button', {name: 'fill form', exact: true});
				const collapsedPlanePreview = page.locator(
					'.djs-element.op-history-preview:visible[data-element-id="subProcess_endEvent"]',
				);
				const childPlanePreview = page.locator(
					'.djs-element.op-history-preview:visible[data-element-id="Activity_04hk2q7"]',
				);
				const outerElement = page.locator('.djs-shape[data-element-id="subProcess_endEvent"]');
				const innerElement = page.locator('.djs-shape[data-element-id="Activity_04hk2q7"]');

				await openVariables('?enableVariableHistory=true');
				await expect(outerElement).toBeVisible();
				await expect(innerElement).not.toBeVisible();

				await historyButton.click();
				await historyElementButton.hover();
				await expect(collapsedPlanePreview).toBeVisible();
				await historyElementButton.focus();
				await expect(collapsedPlanePreview).toBeVisible();

				await historyElementButton.click();
				await expect(page).toHaveURL(/(?:[?&])elementInstanceKey=(?:%22)?900111(?:%22)?(?:&|$)/);
				await expect(innerElement).toBeVisible();
				await historyElementButton.hover();
				await expect(childPlanePreview).toBeVisible();
				await historyElementButton.focus();
				await expect(childPlanePreview).toBeVisible();

				const heading = page.getByRole('heading', {name: 'History of order'});
				const parentButton = historyTable.getByRole('button', {name: 'submit application', exact: true});
				await heading.focus();
				await parentButton.hover();
				await expect(collapsedPlanePreview).toBeVisible();
				await expect(page).toHaveURL(/(?:[?&])elementInstanceKey=(?:%22)?900111(?:%22)?(?:&|$)/);
				await heading.hover();
				await expect(innerElement).toBeVisible();
				await parentButton.focus();
				await expect(collapsedPlanePreview).toBeVisible();
				await heading.focus();
				await expect(innerElement).toBeVisible();

				await page.getByRole('button', {name: 'Back to variables'}).click();
				await expect(historyButton).toBeFocused();
				await expect(outerElement).toBeVisible();
				await expect(innerElement).not.toBeVisible();
			},
		);

		historyTest(
			'should retain the visible order and keyboard focus when sorting fails',
			async ({network, openHistory, page}) => {
				await page.clock.install();
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				const firstChange = table.getByRole('row').nth(1);
				await expect(firstChange).toContainText('Variables set');
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
				const sort = table.getByRole('button', {name: 'Sort by time, currently latest first'});
				await sort.click();

				await expectAfterRetries(page, page.getByText("Couldn't sort the changes. Showing the previous order."));
				await expect(sort).toBeFocused();
				await expect(firstChange).toContainText('Variables set');
				network.use(historyPage([created, updated]));
				await page.getByRole('button', {name: 'Try again'}).click();

				await expect(firstChange).toContainText('Instance created');
				await expect(table.getByRole('button', {name: 'Sort by time, currently oldest first'})).toBeVisible();
			},
		);

		historyTest(
			'should resolve the predecessor from the next page boundary after a terminal sort failure',
			async ({network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const oldest: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '15',
					timestamp: '2026-01-14T10:00:00Z',
					value: '{"amount":9007199254740992…',
					isTruncated: true,
				};
				const newest: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '16',
					timestamp: '2026-01-15T10:00:00Z',
					value: '{"amount":9007199254740993}',
					isTruncated: false,
				};
				const newestPadding = Array.from({length: 49}, (_, index) => ({
					...updated,
					variableHistoryItemKey: `${65 - index}`,
					value: `"value-${65 - index}"`,
					isTruncated: false,
				}));
				const oldFullValue = mockGetVariableHistoryItemEndpoint(oldest.variableHistoryItemKey);
				const initialPage = [...newestPadding, newest];
				const boundaryLookupFailure = mockQueryVariableHistoryEndpoint({
					successResponse: new HttpResponse(null, {status: 500}),
				});
				const boundaryLookupSuccess = mockQueryVariableHistoryEndpoint({
					schema: z.object({
						filter: z.object({variableKey: z.literal(variable.variableKey)}),
						sort: z.tuple([z.object({field: z.literal('variableHistoryItemKey'), order: z.literal('DESC')})]),
						page: z.object({after: z.literal('cursor-15'), limit: z.literal(1)}),
					}),
					successResponse: HttpResponse.json(
						createPaginatedResponse({
							items: [oldest],
							page: {totalItems: 1, endCursor: null, startCursor: null, hasMoreTotalItems: false},
						}),
					),
					failureResponse: HttpResponse.json({message: 'Unexpected predecessor lookup payload'}, {status: 500}),
				});
				network.use(
					historyPage(initialPage, 51, 'cursor-15'),
					oldFullValue({successResponse: HttpResponse.json({...oldest, value: '{"amount":9007199254740992}'})}),
				);
				await page.clock.install();
				await openHistory();
				await expect(page.getByText('50 of 51 changes')).toBeVisible();
				const table = page.getByRole('table', {name: 'Changes of order'});
				network.use(boundaryLookupFailure);
				await table.getByRole('button', {name: 'Sort by time, currently latest first'}).click();
				await expectAfterRetries(page, page.getByText("Couldn't sort the changes. Showing the previous order."));
				const newestRow = table.getByRole('row').filter({hasText: '{"amount":9007199254740993}'}).first();
				await newestRow.getByRole('button', {name: 'Expand change'}).click();
				await expectAfterRetries(page, table.getByText("Couldn't load this change"));
				network.use(boundaryLookupSuccess);
				await table
					.getByRole('row')
					.filter({hasText: "Couldn't load this change"})
					.getByRole('button', {name: 'Try again'})
					.click();
				await expect(table.getByText("Couldn't load this change")).not.toBeVisible();
				const previousCopy = table
					.getByRole('group', {name: 'Previous value'})
					.last()
					.getByRole('button', {name: 'Copy to clipboard'});
				const newCopy = table
					.getByRole('group', {name: 'New value'})
					.last()
					.getByRole('button', {name: 'Copy to clipboard'});
				await previousCopy.click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740992}');
				await newCopy.click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740993}');
			},
		);

		historyTest(
			'should resolve previous value from unfiltered history when viewing an element-filtered list',
			async ({network, openVariables, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const filteredVariable = createVariable({
					variableKey: '9011',
					name: 'order-filtered',
					value: '"paid"',
					scopeKey: PROCESS_INSTANCE_ID,
					processInstanceKey: PROCESS_INSTANCE_ID,
				});
				const filteredFirstReviewUpdate = {
					...firstReviewUpdate,
					variableHistoryItemKey: '143',
					variableKey: filteredVariable.variableKey,
					name: filteredVariable.name,
				};
				const filteredApproveUpdate = {
					...approveUpdate,
					variableHistoryItemKey: '144',
					variableKey: filteredVariable.variableKey,
					name: filteredVariable.name,
				};
				const filteredReviewUpdate = {
					...reviewUpdate,
					variableHistoryItemKey: '145',
					variableKey: filteredVariable.variableKey,
					name: filteredVariable.name,
				};
				const filteredCallActivityInputUpdate = {
					...filteredReviewUpdate,
					variableHistoryItemKey: '146',
					value: '"parent-input"',
					variableOperationType: 'CALL_ACTIVITY_INPUT' as const,
				};
				const filteredBoundaryNewest = {
					...filteredReviewUpdate,
					variableHistoryItemKey: '147',
					value: '"boundary-newest"',
					variableOperationType: 'API' as const,
					elementId: null,
					elementInstanceKey: null,
				};
				const filteredBoundaryPrevious = {
					...filteredReviewUpdate,
					variableHistoryItemKey: '148',
					value: '"boundary-previous"',
					variableOperationType: 'API' as const,
					elementId: null,
					elementInstanceKey: null,
				};
				let modelIdFallbackValidated = false;
				let instanceKeyFallbackValidated = false;
				let unfilteredBoundaryFallbackValidated = false;
				network.use(
					mockQueryVariablesEndpoint({
						successResponse: HttpResponse.json(createPaginatedResponse({items: [filteredVariable]})),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(filteredVariable)}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json(
							createElementInstance({
								elementId: 'review-task',
								elementName: 'review-task',
								elementInstanceKey: filteredReviewUpdate.elementInstanceKey ?? '2251799813685392',
								state: 'COMPLETED',
							}),
						),
					}),
					http.post('*/v2/variables/history/search', async ({request}) => {
						const truncateValues = new URL(request.url).searchParams.get('truncateValues');
						const payload = (await request.json()) as {
							filter?: {
								variableKey?: string;
								elementId?: string;
								elementInstanceKey?: string;
								variableHistoryItemKey?: string;
								variableOperationType?: {$neq?: string};
							};
							page?: {after?: string; limit?: number};
						};
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === 'review-task' &&
							payload.filter?.elementInstanceKey === undefined &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.filter?.variableOperationType === undefined &&
							truncateValues === 'true'
						) {
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredReviewUpdate, filteredFirstReviewUpdate],
									page: {
										totalItems: 2,
										startCursor: null,
										endCursor: 'cursor-filtered-review',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.variableHistoryItemKey === filteredReviewUpdate.variableHistoryItemKey &&
							(payload.page?.after === undefined || payload.page.after === null) &&
							payload.page?.limit === 1 &&
							payload.filter?.variableOperationType === undefined &&
							truncateValues === 'true'
						) {
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredReviewUpdate],
									page: {
										totalItems: 1,
										startCursor: null,
										endCursor: 'cursor-anchor-review-45',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === undefined &&
							payload.filter?.elementInstanceKey === undefined &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.page?.after === 'cursor-anchor-review-45' &&
							payload.page?.limit === 1 &&
							payload.filter?.variableOperationType?.$neq === 'CALL_ACTIVITY_INPUT' &&
							truncateValues === 'false'
						) {
							modelIdFallbackValidated = true;
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredApproveUpdate],
									page: {
										totalItems: 1,
										startCursor: null,
										endCursor: 'cursor-predecessor-44',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === undefined &&
							payload.filter?.elementInstanceKey === filteredReviewUpdate.elementInstanceKey &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.filter?.variableOperationType === undefined &&
							truncateValues === 'true'
						) {
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredReviewUpdate],
									page: {
										totalItems: 1,
										startCursor: null,
										endCursor: 'cursor-filtered-instance',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === undefined &&
							payload.filter?.elementInstanceKey === undefined &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.page?.after === 'cursor-anchor-review-45' &&
							payload.page?.limit === 1 &&
							payload.filter?.variableOperationType === undefined &&
							truncateValues === 'false'
						) {
							instanceKeyFallbackValidated = true;
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredCallActivityInputUpdate],
									page: {
										totalItems: 1,
										startCursor: null,
										endCursor: 'cursor-predecessor-instance',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === undefined &&
							payload.filter?.elementInstanceKey === undefined &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.filter?.variableOperationType === undefined &&
							payload.page?.after === undefined &&
							payload.page?.limit === 50 &&
							truncateValues === 'true'
						) {
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredBoundaryNewest],
									page: {
										totalItems: 2,
										startCursor: null,
										endCursor: 'cursor-unfiltered-boundary',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						if (
							payload.filter?.variableKey === filteredVariable.variableKey &&
							payload.filter?.elementId === undefined &&
							payload.filter?.elementInstanceKey === undefined &&
							payload.filter?.variableHistoryItemKey === undefined &&
							payload.page?.after === 'cursor-unfiltered-boundary' &&
							payload.page?.limit === 1 &&
							payload.filter?.variableOperationType === undefined &&
							truncateValues === 'false'
						) {
							unfilteredBoundaryFallbackValidated = true;
							return HttpResponse.json(
								createPaginatedResponse({
									items: [filteredBoundaryPrevious],
									page: {
										totalItems: 1,
										startCursor: null,
										endCursor: 'cursor-predecessor-unfiltered',
										hasMoreTotalItems: false,
									},
								}),
							);
						}
						return HttpResponse.json({message: 'Unexpected variable history payload'}, {status: 500});
					}),
				);
				await openVariables(
					`?enableVariableHistory=true&variableHistory=${filteredVariable.variableKey}&variableHistoryElementId=review-task`,
				);

				const table = page.getByRole('table', {name: 'Changes of order'});
				await expect(page.getByRole('button', {name: 'Remove filter: review-task'})).toBeVisible();
				await expect(table.getByRole('button', {name: 'Collapse change'})).toHaveCount(0);
				const filteredRow = table.getByRole('row').filter({hasText: filteredReviewUpdate.value}).first();
				await filteredRow.getByRole('button', {name: 'Expand change'}).click();
				const detailsRow = table.getByRole('row').filter({hasText: 'Previous value'}).first();
				await expect(detailsRow).toContainText(filteredApproveUpdate.value);
				await expect(detailsRow).toContainText(filteredReviewUpdate.value);
				await expect(detailsRow).not.toContainText(filteredFirstReviewUpdate.value);
				await expect(detailsRow.getByText('Not recorded')).toHaveCount(0);

				await openVariables(
					`?enableVariableHistory=true&variableHistory=${filteredVariable.variableKey}&variableHistoryElementInstanceKey=${filteredReviewUpdate.elementInstanceKey}`,
				);
				const byInstanceTable = page.getByRole('table', {name: 'Changes of order'});
				await byInstanceTable.getByRole('button', {name: 'Expand change'}).first().click();
				const byInstanceDetails = byInstanceTable.getByRole('row').filter({hasText: 'Previous value'}).first();
				await expect(byInstanceDetails).toContainText(filteredCallActivityInputUpdate.value);

				await openVariables(`?enableVariableHistory=true&variableHistory=${filteredVariable.variableKey}`);
				const unfilteredTable = page.getByRole('table', {name: 'Changes of order'});
				await unfilteredTable.getByRole('button', {name: 'Expand change'}).first().click();
				const unfilteredDetails = unfilteredTable.getByRole('row').filter({hasText: 'Previous value'}).first();
				await expect(unfilteredDetails).toContainText(filteredBoundaryPrevious.value);
				expect(modelIdFallbackValidated).toBe(true);
				expect(instanceKeyFallbackValidated).toBe(true);
				expect(unfilteredBoundaryFallbackValidated).toBe(true);
			},
		);

		historyTest(
			'should recover from a failed refresh after showing no recorded changes',
			async ({network, openHistory, page}) => {
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					historyPage([]),
				);
				await openHistory();
				await expect(page.getByText('No recorded changes')).toBeVisible();
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));

				await expect(page.getByText("Couldn't refresh the changes")).toBeVisible({timeout: 20_000});
				network.use(historyPage([created]));
				await page.getByRole('button', {name: 'Try again'}).click();

				await expect(page.getByText('1 of 1 change')).toBeVisible();
				await expect(page.getByRole('cell', {name: 'Instance created'})).toBeVisible();
			},
		);

		historyTest(
			'should show past changes while the current value is unavailable and recover on retry',
			async ({network, openHistory, page}) => {
				network.use(mockGetVariableEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
				await openHistory();
				const panel = page.getByRole('region', {name: 'History of order'});
				const status = panel.getByRole('status', {name: 'Current value'});
				await expect(status).toHaveText('Loading variable value');
				await expect(page.getByRole('cell', {name: 'Instance created'})).toBeVisible();
				await expect(page.getByText("Couldn't load the current variable")).toBeVisible({timeout: 20_000});

				network.use(mockGetVariableEndpoint({successResponse: HttpResponse.json(variable)}));
				await page.getByRole('button', {name: 'Try again'}).click();

				await expect(panel.getByText('Global', {exact: true})).toBeVisible();
				await expect(panel.getByText('"paid"', {exact: true})).toBeVisible();
				await expect(status).toBeEmpty();
				await expect(panel.getByText("Couldn't load the current variable")).not.toBeVisible();
			},
		);

		historyTest(
			'should compare previous and new values, recover a failed truncated read, and open the full diff',
			async ({network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const mockFullValue = mockGetVariableHistoryItemEndpoint(updated.variableHistoryItemKey);
				network.use(mockFullValue({successResponse: new HttpResponse(null, {status: 500}), delay: 500}));
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				const createdRow = table.getByRole('row').filter({hasText: 'Instance created'});
				await createdRow.getByRole('button', {name: 'Expand change'}).click();
				const previous = table.getByRole('group', {name: 'Previous value'});
				const next = table.getByRole('group', {name: 'New value'});
				await expect(previous.getByText('Initial value')).toBeVisible();
				await expect(next).toBeVisible();
				await expect(table.getByRole('button', {name: 'Copy to clipboard'})).toHaveCount(1);
				await createdRow.getByRole('button', {name: 'Collapse change'}).click();

				await table
					.getByRole('row')
					.filter({hasText: 'Variables set'})
					.getByRole('button', {name: 'Expand change'})
					.click();
				await expect(table.getByText('Loading change')).toBeVisible();
				await expect(table.getByText("Couldn't load this change")).toBeVisible({timeout: 20_000});

				network.use(mockFullValue({successResponse: HttpResponse.json({...updated, value: '"paid in full"'})}));
				await table.getByRole('button', {name: 'Try again'}).click();
				await expect(previous).toBeVisible();
				await expect(next).toBeVisible();
				await expect(table.getByText("Couldn't load this change")).not.toBeVisible();
				const detailsRow = table
					.getByRole('row')
					.filter({has: page.getByRole('button', {name: 'Open full diff'})})
					.first();
				const openFullDiffButton = detailsRow.getByRole('button', {name: 'Open full diff'});
				await expect(detailsRow).toContainText(created.value);
				await expect(detailsRow).toContainText('"paid in full"');
				await expect(detailsRow.getByRole('textbox', {name: 'Previous value'})).toBeVisible();
				await expect(detailsRow.getByRole('textbox', {name: 'New value'})).toBeVisible();
				await expect(table.getByRole('button', {name: 'Copy to clipboard'})).toHaveCount(2);
				await previous.getByRole('button', {name: 'Copy to clipboard'}).click();
				await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(created.value);
				await next.getByRole('button', {name: 'Copy to clipboard'}).click();
				await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe('"paid in full"');
				await openFullDiffButton.focus();
				await page.keyboard.press('Enter');
				const fullDiff = page.getByRole('dialog', {name: /Change of order by demo/});
				await expect(fullDiff).toBeVisible();
				await expect(fullDiff.getByRole('textbox', {name: 'Previous value'})).toBeVisible();
				await expect(fullDiff.getByRole('textbox', {name: 'New value'})).toBeVisible();
				await page.keyboard.press('Escape');
				await expect(openFullDiffButton).toBeFocused();
				await page.keyboard.press('Enter');
				await expect(fullDiff).toBeVisible();
				await fullDiff.getByRole('button', {name: 'Close'}).first().click();
				await expect(openFullDiffButton).toBeFocused();
				await table
					.getByRole('row')
					.filter({hasText: 'Variables set'})
					.getByRole('button', {name: 'Collapse change'})
					.click();
				const sortButton = table.getByRole('button', {name: /Sort by time,/});
				await sortButton.click();
				await expect(sortButton).toBeFocused();
				await expect(table.getByRole('button', {name: /Sort by time,/})).toBeVisible();
			},
		);

		historyTest(
			'should preserve large integer lexemes in inline and full diff renderers',
			async ({network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const previous: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '51',
					timestamp: '2026-01-15T10:00:00Z',
					value: '{"amount":9007199254740992}',
					isTruncated: false,
				};
				const changed: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '52',
					timestamp: '2026-01-16T10:00:00Z',
					value: '{"amount":9007199254740993}',
					isTruncated: false,
				};
				network.use(historyPage([changed, previous]));
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				await table
					.getByRole('row')
					.filter({hasText: 'Variables set'})
					.first()
					.getByRole('button', {name: 'Expand change'})
					.click();
				const detailsRow = table
					.getByRole('row')
					.filter({has: page.getByRole('button', {name: 'Open full diff'})})
					.first();
				const previousValue = table.getByRole('group', {name: 'Previous value'}).last();
				const newValue = table.getByRole('group', {name: 'New value'}).last();
				await expect(detailsRow).toContainText('9007199254740992');
				await expect(detailsRow).toContainText('9007199254740993');
				await previousValue.getByRole('button', {name: 'Copy to clipboard'}).click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740992}');
				await newValue.getByRole('button', {name: 'Copy to clipboard'}).click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740993}');
				await table.getByRole('button', {name: 'Open full diff'}).click();
				const fullDiff = page.getByRole('dialog', {name: /Change of order by demo/});
				await expect(fullDiff).toBeVisible();
				await expect(fullDiff).toContainText('9007199254740992');
				await expect(fullDiff).toContainText('9007199254740993');
			},
		);

		historyTest(
			'should show Not recorded when a non-create change has no predecessor',
			async ({network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const orphanedUpdate: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '61',
					timestamp: '2026-01-16T10:00:00Z',
					operationType: 'UPDATE',
					value: '{"amount":9007199254740993}',
					isTruncated: false,
				};
				network.use(historyPage([orphanedUpdate], 1, null));
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				await table
					.getByRole('row')
					.filter({hasText: 'Variables set'})
					.first()
					.getByRole('button', {name: 'Expand change'})
					.click();
				const previousValue = table.getByRole('group', {name: 'Previous value'}).last();
				const newValue = table.getByRole('group', {name: 'New value'}).last();
				const detailsRow = table
					.getByRole('row')
					.filter({has: page.getByRole('group', {name: 'Previous value'})})
					.first();
				await expect(previousValue.getByText('Not recorded')).toBeVisible();
				await expect(detailsRow).toContainText('9007199254740993');
				await newValue.getByRole('button', {name: 'Copy to clipboard'}).click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740993}');
			},
		);

		historyTest(
			'should show a forbidden entry state without retry or full-diff actions',
			async ({network, openHistory, page}) => {
				const forbiddenEntry: VariableHistoryItem = {
					...updated,
					variableHistoryItemKey: '71',
					value: '{"amount":9007199254740993…',
					isTruncated: true,
				};
				const getForbiddenItem = mockGetVariableHistoryItemEndpoint(forbiddenEntry.variableHistoryItemKey);
				network.use(
					historyPage([forbiddenEntry]),
					getForbiddenItem({successResponse: new HttpResponse(null, {status: 403})}),
				);
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				await table
					.getByRole('row')
					.filter({hasText: 'Variables set'})
					.first()
					.getByRole('button', {name: 'Expand change'})
					.click();

				await expect(table.getByText("You don't have permission to view this change")).toBeVisible();
				await expect(table.getByRole('button', {name: 'Try again'})).not.toBeVisible();
				await expect(table.getByRole('button', {name: 'Open full diff'})).not.toBeVisible();
			},
		);

		historyTest('should keep earlier changes when loading more fails', async ({network, openHistory, page}) => {
			const changes = Array.from({length: 50}, (_, i) => ({
				...updated,
				variableHistoryItemKey: String(100 - i),
				value: `value ${100 - i}`,
			}));
			network.use(historyPage(changes, 51, 'next'));
			await openHistory();
			const table = page.getByRole('table', {name: 'Changes of order'});
			await expect(page.getByText('50 of 51 changes')).toBeVisible();
			network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
			await table.getByText('value 51', {exact: true}).scrollIntoViewIfNeeded();

			await expect(page.getByText("Couldn't load more changes")).toBeVisible({timeout: 20_000});
			await expect(table.getByText('value 51', {exact: true})).toBeVisible();
			network.use(historyPage([created], 51));
			await page.getByRole('button', {name: 'Try again'}).click();
			await expect(page.getByText('51 of 51 changes')).toBeVisible();
			await expect(table.getByRole('cell', {name: 'Instance created'})).toBeVisible();
		});

		historyTest(
			'should explain a missing permission and keep the way back to variables',
			async ({network, openHistory, page}) => {
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
				await openHistory();
				await expect(page.getByText("You don't have permission to view the history of this variable")).toBeVisible();
				await expect(page.getByRole('button', {name: 'Try again'})).not.toBeVisible();
				await page.getByRole('button', {name: 'Back to variables'}).click();
				await expect(page.getByRole('button', {name: 'View history of order'})).toBeVisible();
			},
		);
	});
}

const carbonRemountTest = test.extend<{openHistory: () => Promise<void>}>({
	openHistory: async ({operateProcessInstancePage}, use) => {
		await use(async () => {
			await operateProcessInstancePage.goto(
				PROCESS_INSTANCE_ID,
				`/variables?enableVariableHistory=true&variableHistory=${variable.variableKey}`,
			);
		});
	},
});

carbonRemountTest.describe('Carbon variable history remount', () => {
	carbonRemountTest.use({handlers: [processInstancePanelErrorBaseHandlers, {scope: 'test'}]});
	carbonRemountTest.beforeEach(({network}) => {
		const nonTruncatedUpdated = {...updated, isTruncated: false};
		network.use(
			mockGetProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProcessInstance({state: 'COMPLETED'})),
			}),
			mockQueryVariablesEndpoint({successResponse: HttpResponse.json(createPaginatedResponse({items: [variable]}))}),
			mockGetVariableEndpoint({successResponse: HttpResponse.json(variable)}),
			historyPage([nonTruncatedUpdated, created]),
		);
	});

	carbonRemountTest(
		'should keep expanded state across tab remount and reopen collapsed after leaving history',
		async ({openHistory, page}) => {
			await openHistory();
			const table = page.getByRole('table', {name: 'Changes of order'});
			const updatedRow = table.getByRole('row').filter({hasText: 'Variables set'});
			await updatedRow.getByRole('button', {name: 'Expand change'}).click();
			await expect(updatedRow.getByRole('button', {name: 'Collapse change'})).toBeVisible();

			await page.getByRole('link', {name: 'Listeners'}).click();
			await page.getByRole('link', {name: 'Variables'}).click();

			const remountedRow = page
				.getByRole('table', {name: 'Changes of order'})
				.getByRole('row')
				.filter({hasText: 'Variables set'});
			await expect(remountedRow.getByRole('button', {name: 'Collapse change'})).toBeVisible();
			await page.getByRole('button', {name: 'Back to variables'}).click();
			await page.getByRole('button', {name: 'View history of order'}).click();
			await expect(remountedRow.getByRole('button', {name: 'Expand change'})).toBeVisible();
		},
	);

	carbonRemountTest(
		'should restore the previous reading position after remount once delayed expanded content is ready',
		async ({network, openHistory, page}) => {
			await page.clock.install();
			network.use(http.post('/session/heartbeat', () => new HttpResponse(null, {status: 204})));
			const largeValueLines = 200;
			const rowBeforeRemount: VariableHistoryItem = {
				...updated,
				variableHistoryItemKey: '16',
				timestamp: '2026-01-16T10:00:00Z',
				value: JSON.stringify({lines: Array.from({length: largeValueLines}, (_, line) => `new-line-${line}`)}),
				isTruncated: false,
			};
			const rowAfterRemount: VariableHistoryItem = {
				...rowBeforeRemount,
				value: '{"lines":["new-line-0…',
				isTruncated: true,
			};
			const paddingRows = Array.from({length: 21}, (_, index) => ({
				...updated,
				variableHistoryItemKey: `${37 - index}`,
				value: `"value-${37 - index}"`,
				isTruncated: false,
			}));
			network.use(historyPage([...paddingRows, rowBeforeRemount], 22, null));
			await openHistory();
			const table = page.getByRole('table', {name: 'Changes of order'});
			const row = table.getByRole('row').filter({hasText: '"new-line-0"'}).first();
			await row.getByRole('button', {name: 'Expand change'}).click();
			const detailsRow = table
				.getByRole('row')
				.filter({has: page.getByRole('button', {name: 'Open full diff'})})
				.last();
			const fullDiffButton = detailsRow.getByRole('button', {name: 'Open full diff'});
			await table.hover();
			await page.mouse.wheel(0, 10000);
			await expect(fullDiffButton).toBeInViewport({ratio: 1});

			await page.getByRole('link', {name: 'Listeners'}).click();
			await page.clock.fastForward('00:06:00');
			const fullValue = mockGetVariableHistoryItemEndpoint(rowAfterRemount.variableHistoryItemKey);
			network.use(
				historyPage([...paddingRows, rowAfterRemount], 22, null),
				fullValue({
					successResponse: HttpResponse.json({
						...rowAfterRemount,
						value: JSON.stringify({
							lines: Array.from({length: largeValueLines}, (_, line) => `new-line-${line}`),
						}),
					}),
					delay: 2000,
				}),
			);
			await page.getByRole('link', {name: 'Variables'}).click();

			const remountedTable = page.getByRole('table', {name: 'Changes of order'});
			const remountedRow = remountedTable.getByRole('row').filter({hasText: '{"lines":["new-line-0…'}).first();
			await expect(remountedRow.getByRole('button', {name: 'Collapse change'})).toBeVisible();
			await expect(remountedTable.getByText('Loading change')).toBeVisible();
			await expect(remountedTable.getByText('Loading change')).not.toBeVisible();
			const remountedDetailsRow = remountedTable
				.getByRole('row')
				.filter({has: page.getByRole('button', {name: 'Open full diff'})})
				.last();
			await expect(remountedDetailsRow.getByRole('button', {name: 'Open full diff'})).toBeInViewport({ratio: 1});
		},
	);
});
