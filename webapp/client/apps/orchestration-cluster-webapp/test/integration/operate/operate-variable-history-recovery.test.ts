/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {readFileSync} from 'node:fs';
import {endpoints, type VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import type {Page} from '@playwright/test';
import {HttpResponse, http} from 'msw';
import {z} from 'zod';
import {test, expect} from '#/pw-modules/test-extend';
import {createAuditLog, createQueryAuditLogsResponse} from '#/shared-test-modules/api-mocks/audit-logs';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {createElementInstance} from '#/shared-test-modules/api-mocks/element-instances';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {createVariable} from '#/shared-test-modules/api-mocks/variables';
import {processInstanceHeaderHandlers} from '#/shared-test-modules/process-instance-header-handlers';
import {
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetVariableEndpoint,
	mockGetVariableHistoryItemEndpoint,
	mockQueryAuditLogsEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryVariableHistoryEndpoint,
	mockQueryVariablesEndpoint,
	mockUpdateElementInstanceVariablesEndpoint,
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

async function editOrderInline(page: Page) {
	const header = page.getByRole('region', {name: 'History of order'}).locator('header');
	await header.getByRole('button', {name: 'Edit'}).click();
	await header.getByText(variable.value, {exact: true}).dblclick();
	await page.keyboard.type('pending');
	await expect(header.getByText('"pending"', {exact: true})).toBeVisible();
	await expect(header.getByRole('button', {name: 'Save'})).toBeEnabled();
	return header;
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
			'should keep the audit entry tenant and variable scope in both Operations Logs',
			async ({network, operateOperationsLogPage, operatePreviewOperationsLogPage, page}) => {
				const operationsLogPage = view === 'Carbon' ? operateOperationsLogPage : operatePreviewOperationsLogPage;
				const instance = createProcessInstance({tenantId: 'retail', state: 'COMPLETED'});
				const globalLog = createAuditLog({
					entityType: 'VARIABLE',
					operationType: 'UPDATE',
					entityKey: variable.variableKey,
					entityDescription: variable.name,
					processInstanceKey: PROCESS_INSTANCE_ID,
					elementInstanceKey: PROCESS_INSTANCE_ID,
					tenantId: instance.tenantId,
				});
				const localLog = {
					...globalLog,
					auditLogKey: '2251799813685284',
					entityKey: '9002',
					entityDescription: 'subtotal',
					elementInstanceKey: '2251799813685392',
				};
				network.use(
					...processInstanceHeaderHandlers(instance),
					mockQueryDecisionDefinitionsEndpoint({successResponse: HttpResponse.json(createPaginatedResponse())}),
					mockQueryAuditLogsEndpoint({
						successResponse: HttpResponse.json(createQueryAuditLogsResponse({items: [globalLog, localLog]})),
					}),
				);
				await operationsLogPage.goto('?enableVariableHistory=true&tenantId=all');

				const localLink = page.getByRole('link', {name: 'View history of subtotal'});
				await expect(localLink).toHaveAttribute('href', /[?&]elementInstanceKey=%222251799813685392%22/);
				await expect(localLink).toHaveAttribute('href', /[?&]tenantId=retail\b/);
				const link = page.getByRole('link', {name: 'View history of order'});
				const heading = page.getByRole('heading', {name: 'History of order'});
				await link.click();
				await expect(heading).toBeVisible();
				await expect(page).toHaveURL(/[?&]tenantId=retail\b/);

				await page.getByRole(view === 'Carbon' ? 'link' : 'tab', {name: 'Operations Log', exact: true}).click();
				await expect(link).toHaveAttribute('href', /[?&]tenantId=retail\b/);
				await page.getByRole('row').filter({has: link}).getByRole('button', {name: 'Open details'}).click();
				await page.getByRole('dialog').getByRole('link', {name: 'View history of order'}).click();

				await expect(heading).toBeVisible();
				await expect(page).toHaveURL(
					({searchParams}) => searchParams.get('tenantId') === 'retail' && !searchParams.has('elementInstanceKey'),
				);
			},
		);

		historyTest('should expose an empty gap status before history loads', async ({network, openHistory, page}) => {
			network.use(
				mockQueryVariableHistoryEndpoint({
					successResponse: HttpResponse.json(createPaginatedResponse()),
					delay: 'infinite',
				}),
			);
			await openHistory();

			const header = page.getByRole('region', {name: 'History of order'}).locator('header');
			await expect(header.getByRole('status', {name: /^$/})).toBeEmpty();
		});

		historyTest(
			'should keep changes accessible in a short panel with a gap and a selected element',
			async ({network, openVariables, page}) => {
				await page.setViewportSize({width: 1280, height: 720});
				const change = {
					...reviewUpdate,
					elementId: 'task-1',
					variableOperationType: 'USER_TASK_COMPLETION' as const,
					value: '{"status":"approved","amount":450}',
				};
				network.use(historyPage([change, firstReviewUpdate]));
				await openVariables(`?enableVariableHistory=true&variableHistory=${variable.variableKey}&elementId=task-1`);

				await expect(page.getByRole('status', {name: 'Earlier changes not recorded'})).toBeInViewport({ratio: 1});
				await expect(page.getByRole('button', {name: 'Show only changes at Review invoice'})).toBeInViewport({
					ratio: 1,
				});
				const table = page.getByRole('table', {name: 'Changes of order'});
				await expect(table.getByRole('button', {name: 'Expand change'}).first()).toBeInViewport({ratio: 1});
			},
		);

		historyTest(
			'should respect scrolling away while an expanded change loads and scroll again on re-expansion',
			async ({network, openHistory, page}) => {
				const changes = Array.from({length: 20}, (_, index) => ({
					...reviewUpdate,
					variableHistoryItemKey: String(62 - index),
					value: `change ${index}`,
				}));
				let releaseValue!: () => void;
				const pendingValue = new Promise<void>((resolve) => {
					releaseValue = resolve;
				});
				network.use(
					historyPage([...changes, updated, created]),
					http.get(endpoints.getVariableHistoryItem.getUrl(updated), async () => {
						await pendingValue;
						return HttpResponse.json({...updated, value: '"paid"', isTruncated: false});
					}),
				);
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				const newest = table.getByText('change 0', {exact: true});
				const row = table.getByRole('row').filter({hasText: updated.value});
				await row.getByRole('button', {name: 'Expand change'}).click();
				await expect(table.getByText('Loading change')).toBeVisible();
				await page.mouse.wheel(0, -10000);
				await expect(newest).toBeInViewport();
				releaseValue();

				await expect(table.getByRole('textbox', {name: 'New value'})).toBeVisible();
				await expect(newest).toBeInViewport();
				await row.getByRole('button', {name: 'Collapse change'}).click();
				await row.getByRole('button', {name: 'Expand change'}).click();
				await expect(table.getByRole('button', {name: 'Open full diff'})).toBeInViewport({ratio: 1});
			},
		);

		if (view === 'Design System') {
			historyTest(
				'should not restore expanded rows on tab remount and should still allow manual re-expansion',
				async ({network, openHistory, page}) => {
					const changes = Array.from({length: 20}, (_, index) => ({
						...reviewUpdate,
						variableHistoryItemKey: String(120 - index),
						value: JSON.stringify(`change ${index}`),
					}));
					network.use(
						historyPage(changes),
						mockQueryAuditLogsEndpoint({
							successResponse: HttpResponse.json(createQueryAuditLogsResponse()),
						}),
					);
					await openHistory();
					const table = page.getByRole('table', {name: 'Changes of order'});
					const newest = table.getByText('"change 0"', {exact: true});
					const targetRow = table.getByRole('row').filter({hasText: '"change 19"'}).first();
					await targetRow.getByRole('button', {name: 'Expand change'}).click();
					await expect(table.getByRole('button', {name: 'Open full diff'})).toBeInViewport({ratio: 1});
					await table.hover();
					await page.mouse.wheel(0, -10000);
					await expect(newest).toBeInViewport();

					await page.getByRole('tab', {name: 'Operations Log', exact: true}).click();
					await expect(table).toHaveCount(0);
					await page.getByRole('tab', {name: 'Variables', exact: true}).click();

					await expect(newest).toBeInViewport();
					await expect(targetRow.getByRole('button', {name: 'Expand change'})).toBeVisible();
					await expect(targetRow.getByRole('button', {name: 'Collapse change'})).toHaveCount(0);
					await expect(table.getByRole('button', {name: 'Open full diff'})).toHaveCount(0);

					await targetRow.getByRole('button', {name: 'Expand change'}).click();
					await expect(table.getByRole('button', {name: 'Open full diff'})).toBeInViewport({ratio: 1});
				},
			);

			historyTest.describe('history gap notice', () => {
				historyTest.use({hasTouch: true, viewport: {width: 1440, height: 1300}});
				const gapHeading = 'Earlier changes not recorded';
				const changes = Array.from({length: 50}, (_, i): VariableHistoryItem => ({
					...reviewUpdate,
					variableHistoryItemKey: String(50 - i),
					value: String(50 - i),
				}));

				historyTest(
					'should describe the table in both sort orders and show the reason for the gap',
					async ({network, openHistory, page}) => {
						const table = page.getByRole('table', {name: 'Changes of order'});
						const gapNotice = page.getByRole('status', {name: gapHeading});
						const reason =
							'Recording started after this variable was created, or this cluster does not record the source of those changes.';
						network.use(historyPage(changes));
						await openHistory();

						await expect(gapNotice).toBeInViewport({ratio: 1});
						await expect(table).toHaveAccessibleDescription(gapHeading);
						await expect(gapNotice.getByText(reason)).toBeVisible();
						await expect(page.getByRole('heading', {name: 'History of order'})).toBeFocused();

						network.use(historyPage([...changes].reverse()));
						await table.getByRole('button', {name: 'Sort by time, currently latest first'}).tap();
						await expect(table.getByRole('button', {name: 'Sort by time, currently oldest first'})).toBeVisible();
						await expect(gapNotice).toBeInViewport({ratio: 1});
						await expect(table).toHaveAccessibleDescription(gapHeading);
						await expect(gapNotice.getByText(reason)).toBeVisible();
					},
				);

				for (const [key, headerTabStops, focusedButton] of [
					['Tab', ['Open', 'Edit variable order'], 'Show only changes at Review invoice'],
					['Shift+Tab', [], 'Back to variables'],
				] as const) {
					historyTest(
						`should keep focus on ${focusedButton} when the notice updates and disappears`,
						async ({network, openVariables, page}) => {
							const table = page.getByRole('table', {name: 'Changes of order'});
							const gapNotice = page.getByRole('status', {name: gapHeading});
							const focusedControl = page.getByRole('button', {name: focusedButton});
							await page.clock.install();
							network.use(
								mockGetProcessInstanceEndpoint({
									successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
								}),
								historyPage(changes.slice(-4)),
							);
							await openVariables(
								`?enableVariableHistory=true&variableHistory=${variable.variableKey}&elementId=task-1`,
							);
							await expect(gapNotice).toBeInViewport({ratio: 1});
							await expect(table).toHaveAccessibleDescription(gapHeading);
							await expect(focusedControl).toBeVisible();
							await expect(page.getByRole('heading', {name: 'History of order'})).toBeFocused();
							for (const tabStop of headerTabStops) {
								await page.keyboard.press(key);
								await expect(page.getByRole('button', {name: tabStop, exact: true})).toBeFocused();
							}
							await page.keyboard.press(key);
							await expect(focusedControl).toBeFocused();

							network.use(historyPage(changes));
							await page.clock.fastForward(5_000);
							await expect(page.getByText('50 changes')).toBeVisible();
							await expect(table).toHaveAccessibleDescription(gapHeading);
							await expect(focusedControl).toBeFocused();

							const latest = {...reviewUpdate, variableHistoryItemKey: '51', value: '51'};
							network.use(historyPage([latest, ...changes.slice(0, -1)], 51, 'next'));
							await page.clock.fastForward(5_000);

							await expect(page.getByText('51 changes')).toBeVisible();
							await expect(gapNotice).toHaveCount(0);
							await expect(focusedControl).toBeFocused();
							await expect(table).toHaveAccessibleDescription('');
						},
					);
				}
			});
		}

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
			async ({expectAfterRetries, network, openVariables, page}) => {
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
				await expectAfterRetries(page.getByRole('button', {name: 'Try again'}));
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
				await parentButton.hover();
				await expect(collapsedPlanePreview).toBeVisible();
				await expect(historyElementButton).toBeFocused();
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
			async ({expectAfterRetries, network, openHistory, page}) => {
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				const firstChange = table.getByRole('row').nth(1);
				await expect(firstChange).toContainText('"paid…');
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
				const sort = table.getByRole('button', {name: 'Sort by time, currently latest first'});
				await sort.click();

				await expectAfterRetries(page.getByText("Couldn't sort the changes. Showing the previous order."));
				await expect(sort).toBeFocused();
				await expect(firstChange).toContainText('"paid…');
				network.use(historyPage([created, updated]));
				await page.getByRole('button', {name: 'Try again'}).click();

				await expect(firstChange).toContainText('"new"');
				await expect(table.getByRole('button', {name: 'Sort by time, currently oldest first'})).toBeVisible();
			},
		);

		historyTest(
			'should resolve the predecessor from the next page boundary after a terminal sort failure',
			async ({expectAfterRetries, network, openHistory, page}) => {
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
				await openHistory();
				await expect(page.getByText('51 changes')).toBeVisible();
				const table = page.getByRole('table', {name: 'Changes of order'});
				network.use(boundaryLookupFailure);
				await table.getByRole('button', {name: 'Sort by time, currently latest first'}).click();
				await expectAfterRetries(page.getByText("Couldn't sort the changes. Showing the previous order."));
				const newestRow = table.getByRole('row').filter({hasText: '{"amount":9007199254740993}'}).first();
				await newestRow.getByRole('button', {name: 'Expand change'}).click();
				await expectAfterRetries(table.getByText("Couldn't load this change"));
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
					.getByRole('button', {name: 'Copy previous value'});
				const newCopy = table
					.getByRole('group', {name: 'New value'})
					.last()
					.getByRole('button', {name: 'Copy new value'});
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
					value: reviewUpdate.value,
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
				const parentInput: VariableHistoryItem = {
					...created,
					variableKey: filteredVariable.variableKey,
					variableHistoryItemKey: '142',
					name: filteredVariable.name,
					elementId: 'review-task',
					elementInstanceKey: '2251799813685900',
					variableOperationType: 'CALL_ACTIVITY_INPUT',
					value: '"copied from parent"',
				};
				const changes = [filteredReviewUpdate, filteredApproveUpdate, filteredFirstReviewUpdate, parentInput];
				const requestSchema = z.object({
					filter: z
						.object({
							variableKey: z.literal(filteredVariable.variableKey),
							elementId: z.string().optional(),
							variableHistoryItemKey: z.string().optional(),
							variableOperationType: z.object({$neq: z.literal('CALL_ACTIVITY_INPUT')}).optional(),
						})
						.strict(),
					sort: z.tuple([z.object({field: z.literal('variableHistoryItemKey'), order: z.enum(['ASC', 'DESC'])})]),
					page: z.object({after: z.string().optional(), limit: z.number()}),
				});
				const cursorFor = (item: VariableHistoryItem) => `issued-cursor-${item.variableHistoryItemKey}`;
				network.use(
					mockQueryVariablesEndpoint({
						successResponse: HttpResponse.json(createPaginatedResponse({items: [filteredVariable]})),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(filteredVariable)}),
					http.post('*/v2/variables/history/search', async ({request}) => {
						const parsed = requestSchema.safeParse(await request.json());
						if (!parsed.success) {
							return HttpResponse.json({message: 'Unexpected history query'}, {status: 400});
						}
						const query = parsed.data;
						const {
							filter,
							page: {after, limit},
						} = query;
						if (new URL(request.url).searchParams.get('truncateValues') !== String(after === undefined)) {
							return HttpResponse.json({message: 'Unexpected value projection'}, {status: 400});
						}
						const matches = changes.filter(
							(item) =>
								(filter.elementId === undefined || item.elementId === filter.elementId) &&
								(filter.variableHistoryItemKey === undefined ||
									item.variableHistoryItemKey === filter.variableHistoryItemKey) &&
								(filter.variableOperationType === undefined ||
									item.variableOperationType !== filter.variableOperationType.$neq),
						);
						if (query.sort[0].order === 'ASC') matches.reverse();
						const offset = after === undefined ? 0 : matches.findIndex((item) => cursorFor(item) === after) + 1;
						if (after !== undefined && offset === 0) {
							return HttpResponse.json({message: 'Unknown cursor'}, {status: 400});
						}
						const items = matches.slice(offset, offset + limit);
						const last = items.at(-1);
						return HttpResponse.json(
							createPaginatedResponse({
								items,
								page: {
									totalItems: matches.length,
									startCursor: null,
									endCursor: last ? cursorFor(last) : null,
									hasMoreTotalItems: false,
								},
							}),
						);
					}),
				);
				await openVariables(
					`?enableVariableHistory=true&variableHistory=${filteredVariable.variableKey}&variableHistoryElementId=review-task`,
				);

				const table = page.getByRole('table', {name: 'Changes of order-filtered', exact: true});
				await expect(page.getByRole('button', {name: 'Remove filter: review-task'})).toBeVisible();
				await expect(page.getByText('2 changes', {exact: true})).toBeVisible();
				await expect(table.getByText(parentInput.value, {exact: true})).toHaveCount(0);
				await expect(table.getByRole('button', {name: 'Collapse change'})).toHaveCount(0);
				const filteredRow = table.getByRole('row').filter({hasText: filteredReviewUpdate.value}).first();
				await filteredRow.getByRole('button', {name: 'Expand change'}).click();
				const detailsRow = table.getByRole('row').filter({hasText: 'Previous value'}).first();
				await expect(detailsRow).toContainText(filteredApproveUpdate.value);
				await expect(detailsRow).toContainText(filteredReviewUpdate.value);
				await expect(detailsRow).not.toContainText(filteredFirstReviewUpdate.value);
				await expect(detailsRow.getByText('Not recorded')).toHaveCount(0);
				await filteredRow.getByRole('button', {name: 'Collapse change'}).click();
				await table
					.getByRole('row')
					.filter({hasText: filteredFirstReviewUpdate.value})
					.getByRole('button', {name: 'Expand change'})
					.click();
				await expect(detailsRow).toContainText(parentInput.value);
			},
		);

		historyTest(
			'should keep initial read errors visible until retry on a running instance',
			async ({expectAfterRetries, network, openHistory, page}) => {
				const failedRead = {successResponse: new HttpResponse(null, {status: 500})};
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetVariableEndpoint(failedRead),
					mockQueryVariableHistoryEndpoint(failedRead),
				);
				await openHistory();
				const retry = page.getByRole('button', {name: 'Try again'});
				await expectAfterRetries(retry.nth(1));

				network.use(
					mockGetVariableEndpoint({...failedRead, delay: 'infinite'}),
					mockQueryVariableHistoryEndpoint({...failedRead, delay: 'infinite'}),
				);
				await page.clock.fastForward(5_000);
				await page.clock.fastForward(5_000);
				await expect(page.getByText("Couldn't load the history of this variable")).toBeVisible();
				await expect(page.getByText("Couldn't load the current variable")).toBeVisible();

				network.use(mockGetVariableEndpoint({successResponse: HttpResponse.json(variable)}), historyPage([created]));
				await retry.first().click();
				await expect(retry).toHaveCount(1);
				await retry.click();
				await expect(page.getByRole('cell', {name: '"new"'})).toBeVisible();
				await expect(page.getByText(variable.value, {exact: true})).toBeVisible();

				network.use(
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...variable, value: '"shipped"'})}),
					historyPage([updated, created]),
				);
				await page.clock.fastForward(5_000);
				await expect(page.getByText('"shipped"', {exact: true})).toBeVisible();
				await expect(page.getByText('2 changes')).toBeVisible();
			},
		);

		historyTest(
			'should recover from a failed refresh after showing no recorded changes',
			async ({expectAfterRetries, network, openHistory, page}) => {
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					historyPage([]),
				);
				await openHistory();
				await expect(page.getByText('No recorded changes')).toBeVisible();
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));

				await expectAfterRetries(page.getByText("Couldn't refresh the changes"));
				network.use(historyPage([created]));
				await page.getByRole('button', {name: 'Try again'}).click();

				await expect(page.getByText('1 change')).toBeVisible();
				await expect(page.getByRole('cell', {name: '"new"'})).toBeVisible();
			},
		);

		historyTest(
			'should show past changes while the current value is unavailable and recover on retry',
			async ({expectAfterRetries, network, openHistory, page}) => {
				network.use(mockGetVariableEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
				await openHistory();
				const panel = page.getByRole('region', {name: 'History of order'});
				const status = panel.getByRole('status', {name: 'Current value'});
				await expect(status).toHaveText('Loading variable value');
				await expect(page.getByRole('cell', {name: '"new"'})).toBeVisible();
				await expectAfterRetries(page.getByText("Couldn't load the current variable"));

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
			async ({expectAfterRetries, network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const mockFullValue = mockGetVariableHistoryItemEndpoint(updated.variableHistoryItemKey);
				network.use(mockFullValue({successResponse: new HttpResponse(null, {status: 500}), delay: 500}));
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				const createdRow = table.getByRole('row').filter({hasText: '"new"'});
				await createdRow.getByRole('button', {name: 'Expand change'}).click();
				const previous = table.getByRole('group', {name: 'Previous value'});
				const next = table.getByRole('group', {name: 'New value'});
				await expect(
					table.getByRole('group', {name: 'Initial value'}).getByRole('button', {name: 'Copy initial value'}),
				).toBeVisible();
				await expect(previous).toHaveCount(0);
				await expect(next).toHaveCount(0);
				await table.getByRole('button', {name: 'Open full value'}).click();
				const fullValue = page.getByRole('dialog', {name: /Change of order by demo/});
				await expect(fullValue.getByRole('textbox', {name: 'Initial value'})).toBeVisible();
				await expect(fullValue.getByRole('textbox')).toHaveCount(1);
				await fullValue.getByRole('button', {name: 'Close'}).first().click();
				await createdRow.getByRole('button', {name: 'Collapse change'}).click();

				await table.getByRole('row').filter({hasText: '"paid…'}).getByRole('button', {name: 'Expand change'}).click();
				await expect(table.getByText('Loading change')).toBeVisible();
				await expectAfterRetries(table.getByText("Couldn't load this change"));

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
				await expect(table.getByRole('button', {name: /^Copy (previous|new) value$/})).toHaveCount(2);
				await previous.getByRole('button', {name: 'Copy previous value'}).click();
				await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(created.value);
				await next.getByRole('button', {name: 'Copy new value'}).click();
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
				await table.getByRole('row').filter({hasText: '"paid…'}).getByRole('button', {name: 'Collapse change'}).click();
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
					.filter({hasText: '9007199254740993'})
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
				await previousValue.getByRole('button', {name: 'Copy previous value'}).click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740992}');
				await newValue.getByRole('button', {name: 'Copy new value'}).click();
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
			'should keep the inline and full diff when the previous value was not recorded',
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
					.filter({hasText: '9007199254740993'})
					.first()
					.getByRole('button', {name: 'Expand change'})
					.click();
				const newValue = table.getByRole('group', {name: 'New value'}).last();
				const detailsRow = table
					.getByRole('row')
					.filter({has: page.getByRole('group', {name: 'New value'})})
					.first();
				await expect(detailsRow.getByRole('textbox', {name: 'Previous value not recorded'})).toBeVisible();
				await expect(detailsRow.getByRole('textbox', {name: 'New value'})).toBeVisible();
				await expect(detailsRow.getByRole('button', {name: 'Copy previous value'})).toHaveCount(0);
				await expect(detailsRow).toContainText('9007199254740993');
				await newValue.getByRole('button', {name: 'Copy new value'}).click();
				await expect
					.poll(() => page.evaluate(() => navigator.clipboard.readText()))
					.toBe('{"amount":9007199254740993}');
				await detailsRow.getByRole('button', {name: 'Open full diff'}).click();
				const fullDiff = page.getByRole('dialog', {name: /Change of order by demo/});
				await expect(fullDiff.getByRole('textbox', {name: 'Previous value not recorded'})).toBeVisible();
				await expect(fullDiff.getByRole('textbox', {name: 'New value'})).toBeVisible();
				await expect(fullDiff).toContainText('9007199254740993');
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
					.filter({hasText: '9007199254740993'})
					.first()
					.getByRole('button', {name: 'Expand change'})
					.click();

				await expect(table.getByText("You don't have permission to view this change")).toBeVisible();
				await expect(
					table.getByText('Ask your admin for the Read process instance permission on My Process.'),
				).toBeVisible();
				await expect(table.getByRole('button', {name: 'Try again'})).not.toBeVisible();
				await expect(table.getByRole('button', {name: 'Open full diff'})).not.toBeVisible();
			},
		);

		historyTest(
			'should keep earlier changes when loading more fails',
			async ({expectAfterRetries, network, openHistory, page}) => {
				const changes = Array.from({length: 50}, (_, i) => ({
					...updated,
					variableHistoryItemKey: String(100 - i),
					value: `value ${100 - i}`,
				}));
				network.use(historyPage(changes, 51, 'next'));
				await openHistory();
				const table = page.getByRole('table', {name: 'Changes of order'});
				await expect(page.getByText('51 changes')).toBeVisible();
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 500})}));
				await table.getByText('value 51', {exact: true}).scrollIntoViewIfNeeded();

				await expectAfterRetries(page.getByText("Couldn't load more changes"));
				await expect(table.getByText('value 51', {exact: true})).toBeVisible();
				network.use(historyPage([created], 51));
				await page.getByRole('button', {name: 'Try again'}).click();
				await expect(page.getByText('51 changes')).toBeVisible();
				await expect(table.getByRole('cell', {name: '"new"'})).toBeVisible();
			},
		);

		historyTest('should show the operation of a change in its details', async ({openHistory, page}) => {
			await openHistory();
			const table = page.getByRole('table', {name: 'Changes of order'});
			await table.getByRole('row').filter({hasText: '"new"'}).getByRole('button', {name: 'Expand change'}).click();

			await expect(table.getByRole('columnheader', {name: 'Operation'})).toHaveCount(0);
			await expect(table.getByText('Operation', {exact: true})).toBeVisible();
			await expect(table.getByText('Instance created', {exact: true})).toBeVisible();
		});

		historyTest(
			'should keep long variable names visible as code in the heading',
			async ({network, openHistory, page}) => {
				await page.setViewportSize({width: 1280, height: 900});
				const name = 'invoiceApprovalWorkflowDocumentVerificationReviewersAndComplianceOfficerNotificationPreferences';
				network.use(
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...variable, name})}),
					historyPage([{...created, name}]),
				);
				await openHistory();

				const heading = page.getByRole('heading', {name: `History of ${name}`});
				await expect(heading.getByRole('code')).toHaveText(name);
				await expect(heading).toBeInViewport({ratio: 1});
			},
		);

		historyTest(
			'should show a local scope next to the heading with its full element name',
			async ({network, openHistory, page}) => {
				network.use(
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(collapsedSubprocessElementInstance)}),
					mockGetVariableEndpoint({
						successResponse: HttpResponse.json({
							...variable,
							scopeKey: collapsedSubprocessElementInstance.elementInstanceKey,
						}),
					}),
				);
				await openHistory();

				await expect(page.getByTitle('Local · fill form', {exact: true})).toBeVisible();
			},
		);

		historyTest(
			'should preserve large integers when viewing, copying and editing the full current value',
			async ({network, openHistory, page}) => {
				await page.context().grantPermissions(['clipboard-read', 'clipboard-write']);
				const value = '{"amount":9007199254740993,"status":"new"}';
				const edited = '{"amount":9007199254740993,"status":"paid"}';
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...variable, value})}),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await header.getByRole('button', {name: 'Open', exact: true}).click();
				const dialog = page.getByRole('dialog', {name: 'Full value of order'});
				await expect(dialog).toContainText('9007199254740993');
				await dialog.getByRole('button', {name: 'Copy', exact: true}).click();
				await expect.poll(() => page.evaluate(() => navigator.clipboard.readText())).toBe(`{"order":${value}}`);

				await dialog.getByRole('button', {name: 'Edit'}).click();
				const editor = page.getByRole('dialog', {name: 'Edit Variable "order"'});
				await editor.getByText('"new"', {exact: true}).dblclick();
				await page.keyboard.type('paid');
				network.use(
					mockUpdateElementInstanceVariablesEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...variable, value: edited})}),
				);
				const update = page.waitForRequest(
					endpoints.updateElementInstanceVariables.getUrl({elementInstanceKey: PROCESS_INSTANCE_ID}),
				);
				await editor.getByRole('button', {name: 'Apply'}).click();

				expect((await update).postData()).toBe(`{"variables":{"order":${edited}},"local":true}`);
				await expect(page.getByText('Variable updated')).toBeVisible();
				await expect(header.getByText(edited, {exact: true})).toBeVisible();
			},
		);

		for (const [status, message] of [
			[403, "You don't have permission to perform this operation"],
			[500, 'Variable could not be saved'],
		] as const) {
			historyTest(`should report a rejected current value update (${status})`, async ({network, openHistory, page}) => {
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockUpdateElementInstanceVariablesEndpoint({successResponse: new HttpResponse(null, {status})}),
				);
				await openHistory();
				const header = await editOrderInline(page);
				await header.getByRole('button', {name: 'Save'}).click();

				await expect(page.getByText(message, {exact: true})).toBeVisible();
				await expect(page.getByText('Variable updated', {exact: true})).toHaveCount(0);
			});
		}

		historyTest(
			'should keep the inline draft when another update arrives and show the latest value on exit',
			async ({network, openHistory, page}) => {
				await page.clock.install();
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
				);
				await openHistory();
				const header = await editOrderInline(page);
				const shipped = {
					...updated,
					variableHistoryItemKey: '47',
					timestamp: '2026-01-17T10:00:00Z',
					value: '"shipped"',
					isTruncated: false,
				};
				network.use(
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...variable, value: shipped.value})}),
					historyPage([shipped, updated, created]),
				);
				await page.clock.fastForward(5_000);

				await expect(page.getByRole('cell', {name: shipped.value})).toBeVisible();
				await expect(header.getByText('"pending"', {exact: true})).toBeVisible();
				await header.getByRole('button', {name: 'Exit'}).click();
				await expect(header.getByText(shipped.value, {exact: true})).toBeVisible();
			},
		);

		historyTest(
			'should reject a lossy decimal and save the corrected value in its own scope',
			async ({network, openHistory, page}) => {
				const scopeKey = collapsedSubprocessElementInstance.elementInstanceKey;
				const localVariable = {...variable, value: '9007199254740997', scopeKey};
				const edited = '9007199254740996.0';
				const saved = '9.007199254740996E15';
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'SUSPENDED'})),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json(
							createElementInstance({
								elementInstanceKey: scopeKey,
								elementId: 'subProcess_endEvent',
								type: 'SUB_PROCESS',
								state: 'ACTIVE',
							}),
						),
					}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(localVariable)}),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await header.getByRole('button', {name: 'Edit'}).click();
				await header.getByText(localVariable.value, {exact: true}).click();
				await expect(header.getByRole('textbox', {name: 'order'})).toBeFocused();
				await page.keyboard.press('End');
				await page.keyboard.type('.0');
				await header.getByRole('button', {name: 'Save'}).click();

				await expect(header.getByRole('alert')).toContainText('Saving would round a number.');
				await expect(header.getByRole('textbox', {name: 'order'})).toHaveAttribute('aria-invalid', 'true');
				await expect(header.getByRole('button', {name: 'Exit'})).toBeEnabled();
				await header.getByText('9007199254740997.0', {exact: true}).click();
				await expect(header.getByRole('textbox', {name: 'order'})).toBeFocused();
				await page.keyboard.press('End');
				await page.keyboard.press('Shift+Home');
				await page.keyboard.type(edited);
				await expect(header.getByText(edited, {exact: true})).toBeVisible();
				await expect(header.getByRole('alert')).toHaveCount(0);
				await expect(header.getByRole('textbox', {name: 'order'})).toHaveAttribute('aria-invalid', 'false');

				network.use(
					mockUpdateElementInstanceVariablesEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json(localVariable), once: true}),
					mockGetVariableEndpoint({successResponse: HttpResponse.json({...localVariable, value: saved})}),
				);
				const update = page.waitForRequest(
					endpoints.updateElementInstanceVariables.getUrl({elementInstanceKey: scopeKey}),
				);
				await header.getByRole('button', {name: 'Save'}).click();

				expect((await update).postData()).toBe(`{"variables":{"order":${edited}},"local":true}`);
				await expect(page.getByText('Variable updated')).toBeVisible();
				await expect(header.getByText(saved, {exact: true})).toBeVisible();
			},
		);

		historyTest(
			'should explain why the browser cannot save an exact number and keep the edit',
			async ({network, openHistory, page}) => {
				await page.addInitScript(() => {
					Reflect.deleteProperty(JSON, 'rawJSON');
				});
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetVariableEndpoint({
						successResponse: HttpResponse.json({...variable, value: '900719925474099'}),
					}),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await header.getByRole('button', {name: 'Open', exact: true}).click();
				await page.getByRole('dialog', {name: 'Full value of order'}).getByRole('button', {name: 'Edit'}).click();
				const editor = page.getByRole('dialog', {name: 'Edit Variable "order"'});
				await editor.getByText('900719925474099', {exact: true}).click();
				await expect(editor.getByRole('textbox')).toBeFocused();
				await page.keyboard.press('End');
				await page.keyboard.type('3');
				await editor.getByRole('button', {name: 'Apply'}).click();

				await expect(header.getByRole('alert')).toContainText(
					'This browser cannot save this number without losing precision.',
				);
				await expect(header.getByText('9007199254740993', {exact: true})).toBeVisible();
				await expect(header.getByRole('textbox', {name: 'order'})).toHaveAttribute('aria-invalid', 'true');
				await expect(header.getByRole('button', {name: 'Exit'})).toBeEnabled();
			},
		);

		historyTest('should not offer editing the current value of a completed instance', async ({openHistory, page}) => {
			await openHistory();
			const header = page.getByRole('region', {name: 'History of order'}).locator('header');

			await expect(header.getByRole('button', {name: 'Open', exact: true})).toBeVisible();
			await expect(header.getByRole('button', {name: 'Edit'})).toHaveCount(0);
		});

		historyTest(
			'should keep editing a global variable after selecting a completed element from history',
			async ({network, openHistory, page}) => {
				const elementInstanceKey = '2251799813685392';
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json(
							createElementInstance({elementId: 'task-1', elementInstanceKey, state: 'COMPLETED'}),
						),
					}),
					historyPage([{...updated, elementId: 'task-1', elementInstanceKey}, created]),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await expect(header.getByRole('button', {name: 'Edit'})).toBeVisible();
				await page
					.getByRole('table', {name: 'Changes of order'})
					.getByRole('button', {name: 'Review invoice', exact: true})
					.click();

				await expect(page).toHaveURL(({searchParams}) => searchParams.has('elementInstanceKey'));
				await expect(header.getByRole('button', {name: 'Edit'})).toBeVisible();
			},
		);

		historyTest(
			'should not offer editing a local variable whose scope is no longer active',
			async ({network, openHistory, page}) => {
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(collapsedSubprocessElementInstance)}),
					mockGetVariableEndpoint({
						successResponse: HttpResponse.json({
							...variable,
							scopeKey: collapsedSubprocessElementInstance.elementInstanceKey,
						}),
					}),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');

				await expect(header.getByText('Local · fill form', {exact: true})).toBeVisible();
				await expect(header.getByRole('button', {name: 'Open', exact: true})).toBeVisible();
				await expect(header.getByRole('button', {name: 'Edit'})).toHaveCount(0);
			},
		);

		historyTest(
			'should prevent saving an inline edit when the scope of a local variable completes',
			async ({network, openHistory, page}) => {
				await page.clock.install();
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json({...collapsedSubprocessElementInstance, state: 'ACTIVE'}),
					}),
					mockGetVariableEndpoint({
						successResponse: HttpResponse.json({
							...variable,
							scopeKey: collapsedSubprocessElementInstance.elementInstanceKey,
						}),
					}),
				);
				await openHistory();
				const header = await editOrderInline(page);

				network.use(
					mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(collapsedSubprocessElementInstance)}),
				);
				await page.clock.fastForward(5_000);

				await expect(header.getByRole('button', {name: 'Save'})).toHaveCount(0);
				await expect(header.getByText(variable.value, {exact: true})).toBeVisible();
				await expect(header.getByRole('button', {name: 'Open', exact: true})).toBeVisible();
				await expect(header.getByRole('button', {name: 'Edit'})).toHaveCount(0);
			},
		);

		historyTest(
			'should close the full value being edited when the scope of a local variable completes',
			async ({network, openHistory, page}) => {
				await page.clock.install();
				network.use(
					mockGetProcessInstanceEndpoint({
						successResponse: HttpResponse.json(createProcessInstance({state: 'ACTIVE'})),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(collapsedSubprocessXml)}),
					mockGetElementInstanceEndpoint({
						successResponse: HttpResponse.json({...collapsedSubprocessElementInstance, state: 'ACTIVE'}),
					}),
					mockGetVariableEndpoint({
						successResponse: HttpResponse.json({
							...variable,
							scopeKey: collapsedSubprocessElementInstance.elementInstanceKey,
						}),
					}),
				);
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await header.getByRole('button', {name: 'Open', exact: true}).click();
				await page.getByRole('dialog', {name: 'Full value of order'}).getByRole('button', {name: 'Edit'}).click();
				const editDialog = page.getByRole('dialog', {name: 'Edit Variable "order"'});
				await expect(editDialog.getByRole('button', {name: 'Apply'})).toBeVisible();

				network.use(
					mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(collapsedSubprocessElementInstance)}),
				);
				await page.clock.fastForward(5_000);

				await expect(editDialog).toHaveCount(0);
				await expect(header.getByRole('button', {name: 'Edit'})).toHaveCount(0);
			},
		);

		historyTest(
			'should explain a missing permission when opening the full current value',
			async ({network, openHistory, page}) => {
				await page.clock.install();
				await openHistory();
				const header = page.getByRole('region', {name: 'History of order'}).locator('header');
				await expect(header.getByRole('button', {name: 'Open', exact: true})).toBeVisible();

				network.use(mockGetVariableEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
				await page.clock.fastForward(6_000);
				await header.getByRole('button', {name: 'Open', exact: true}).click();

				const notification =
					view === 'Carbon' ? page.getByRole('status') : page.getByRole('region', {name: /^Notifications/});
				await expect(notification.getByText("You don't have permission to view the current variable")).toBeVisible();
				await expect(
					notification.getByText('Ask your admin for the Read process instance permission on My Process.'),
				).toBeVisible();
				await expect(page.getByText('Failed to fetch full order')).toHaveCount(0);
			},
		);

		historyTest(
			'should explain a missing permission and keep the way back to variables',
			async ({network, openHistory, page}) => {
				network.use(mockQueryVariableHistoryEndpoint({successResponse: new HttpResponse(null, {status: 403})}));
				await openHistory();
				await expect(page.getByText("You don't have permission to view the history of this variable")).toBeVisible();
				await expect(
					page.getByText('Ask your admin for the Read process instance permission on My Process.'),
				).toBeVisible();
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
			const updatedRow = table.getByRole('row').filter({hasText: '"paid…'});
			await updatedRow.getByRole('button', {name: 'Expand change'}).click();
			await expect(updatedRow.getByRole('button', {name: 'Collapse change'})).toBeVisible();

			await page.getByRole('link', {name: 'Listeners'}).click();
			await page.getByRole('link', {name: 'Variables'}).click();

			const remountedRow = page
				.getByRole('table', {name: 'Changes of order'})
				.getByRole('row')
				.filter({hasText: '"paid…'});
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
			await expect(detailsRow.getByRole('textbox', {name: 'New value'})).toBeVisible();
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
