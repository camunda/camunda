/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useReducer, useState} from 'react';
import {afterEach, beforeAll, describe, expect, onTestFinished, vi} from 'vitest';
import {userEvent, type Locator} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {z} from 'zod';
import {useNavigate, useRouterState} from '@tanstack/react-router';
import type {DocumentReference, Variable} from '@camunda/camunda-api-zod-schemas/8.11';
import {Toaster, toast} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {preloadMonaco} from '#/vitest-modules/preload-monaco';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetDocumentEndpoint,
	mockGetElementInstanceEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockGetVariableEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryVariablesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createElementInstance,
	createQueryElementInstancesResponse,
} from '#/shared-test-modules/api-mocks/element-instances';
import {createQueryVariablesByUserTaskResponse, createVariable} from '#/shared-test-modules/api-mocks/variables';
import {variableRow} from '#/shared-test-modules/variable-row';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {ProcessInstancePageProvider} from '../ProcessInstancePageProvider';
import {ProcessInstanceVariables} from './ProcessInstanceVariables';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {addToken, createModificationState} from '../modifications/mocks';
import {initialModificationState, modificationReducer, type Modification} from '../modifications/modificationReducer';
import {isModificationModeEnabled as selectIsModificationModeEnabled} from '../modifications/modificationSelectors';
import {ProcessInstanceModificationFooter} from './ProcessInstanceModificationFooter';

const PROCESS_INSTANCE_ID = '2251799813685280';

afterEach(async () => {
	await cleanup();
	notificationsStore.reset();
	toast.dismiss();
});

function variablesResponse(
	items: Variable[],
	page?: {totalItems?: number; hasMoreTotalItems?: boolean; endCursor?: string | null},
) {
	return HttpResponse.json(createQueryVariablesByUserTaskResponse({items, page}));
}

function renderVariables(
	search = '',
	{
		isModificationModeEnabled: initialModificationMode = false,
		modifications = [],
	}: {isModificationModeEnabled?: boolean; modifications?: Modification[]} = {},
) {
	function Variables() {
		const routeSearch = useRouterState({select: (state) => state.location.search});
		const [isModificationModeEnabled, setIsModificationModeEnabled] = useState(initialModificationMode);
		return (
			<div style={{height: '400px', display: 'flex', flexDirection: 'column'}}>
				<button type="button" onClick={() => setIsModificationModeEnabled(true)}>
					Enter modification mode
				</button>
				<ProcessInstancePageProvider
					processInstanceId={PROCESS_INSTANCE_ID}
					processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})}
					search={processInstanceSearchSchema.parse(routeSearch)}
					modification={{state: createModificationState(modifications), isModificationModeEnabled, dispatch: () => {}}}
				>
					<ProcessInstanceVariables />
				</ProcessInstancePageProvider>
				<Toaster />
				<Notifications />
			</div>
		);
	}

	return renderWithRouter(Variables, {
		path: '/operate/processes/$processInstanceId/variables',
		initialEntry: `/operate/processes/${PROCESS_INSTANCE_ID}/variables${search}`,
	});
}

function renderVariablesWithModificationReducer(search = '') {
	function Variables() {
		const navigate = useNavigate();
		const routeSearch = useRouterState({select: (state) => state.location.search});
		const [state, dispatch] = useReducer(modificationReducer, initialModificationState);

		return (
			<div style={{height: '400px', display: 'flex', flexDirection: 'column'}}>
				<button
					type="button"
					onClick={() => {
						dispatch({type: 'enableModificationMode'});
						dispatch({
							type: 'addModification',
							modification: addToken({elementId: 'task_1', scopeId: 'scope-1'}),
						});
					}}
				>
					Start modification
				</button>
				<button type="button" onClick={() => void navigate({to: '.', search: {}})}>
					Select process
				</button>
				<button type="button" onClick={() => void navigate({to: '.', search: {elementId: 'task_1'}})}>
					Select task
				</button>
				<ProcessInstancePageProvider
					processInstanceId={PROCESS_INSTANCE_ID}
					processInstance={createProcessInstance({processInstanceKey: PROCESS_INSTANCE_ID})}
					search={processInstanceSearchSchema.parse(routeSearch)}
					modification={{state, dispatch, isModificationModeEnabled: selectIsModificationModeEnabled(state)}}
				>
					<ProcessInstanceVariables />
					<ProcessInstanceModificationFooter />
				</ProcessInstancePageProvider>
			</div>
		);
	}

	return renderWithRouter(Variables, {
		path: '/operate/processes/$processInstanceId/variables',
		initialEntry: `/operate/processes/${PROCESS_INSTANCE_ID}/variables${search}`,
	});
}

async function appendToNewValue(group: Locator, text: string) {
	await userEvent.click(group);
	await expect.element(group.getByRole('textbox')).toHaveFocus();
	await userEvent.keyboard(`{End}${text}`);
}

describe('<ProcessInstanceVariables />', () => {
	beforeAll(preloadMonaco, 120_000);

	describe('aggregate copying', () => {
		type PageScenario = {
			description: string;
			count: number;
			totalItems: number;
			hasMoreTotalItems: boolean;
			endCursor?: string | null;
		};

		async function renderVariablePages(
			worker: SetupWorker,
			{count, totalItems, hasMoreTotalItems, endCursor = 'last-item-cursor'}: PageScenario,
		) {
			const items = Array.from({length: count}, (_, index) =>
				createVariable({
					name: `value_${String(index).padStart(2, '0')}`,
					value: String(index),
					variableKey: String(index + 1),
				}),
			);
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse(items, {totalItems, hasMoreTotalItems, endCursor}),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, items.at(-1)!.name)).toBeVisible();

			return {items, copy: screen.getByRole('button', {name: 'Copy variables'})};
		}

		it.for<PageScenario>([
			{description: '49 complete variables', count: 49, totalItems: 49, hasMoreTotalItems: false},
			{description: '50 complete variables', count: 50, totalItems: 50, hasMoreTotalItems: false},
		])('should copy all variables for $description', async (scenario, {worker}) => {
			const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
			onTestFinished(() => writeText.mockRestore());
			const {items, copy} = await renderVariablePages(worker, scenario);

			await expect.element(copy).toBeEnabled();
			await userEvent.click(copy);

			const expected = JSON.stringify(Object.fromEntries(items.map(({name, value}) => [name, JSON.parse(value)])));
			await expect.poll(() => writeText.mock.calls).toEqual([[expected]]);
		});

		it.for<PageScenario>([
			{description: 'a 51st variable beyond the first page', count: 50, totalItems: 51, hasMoreTotalItems: false},
			{description: 'a capped total of 50 variables', count: 50, totalItems: 50, hasMoreTotalItems: true},
			{
				description: 'an incomplete total without a next cursor',
				count: 50,
				totalItems: 51,
				hasMoreTotalItems: false,
				endCursor: null,
			},
			{
				description: 'a capped total without a next cursor',
				count: 50,
				totalItems: 50,
				hasMoreTotalItems: true,
				endCursor: null,
			},
		])('should disable copying for $description', async (scenario, {worker}) => {
			const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
			onTestFinished(() => writeText.mockRestore());
			const {copy} = await renderVariablePages(worker, scenario);

			await expect.element(copy).toBeDisabled();
			expect(writeText).not.toHaveBeenCalled();
		});
	});

	it('should show the process instance variables sorted by name', async ({worker}) => {
		worker.use(
			mockQueryVariablesEndpoint({
				schema: z.object({
					filter: z
						.object({processInstanceKey: z.literal(PROCESS_INSTANCE_ID), scopeKey: z.literal(PROCESS_INSTANCE_ID)})
						.strict(),
					page: z.object({limit: z.literal(50)}).strict(),
					sort: z.tuple([z.object({field: z.literal('name'), order: z.literal('ASC')})]),
				}),
				successResponse: variablesResponse([
					createVariable({name: 'amount', value: '100', variableKey: '1'}),
					createVariable({name: 'customer', value: '{"name":"Jane"}', variableKey: '2'}),
				]),
				failureResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const screen = await renderVariables();

		await expect.element(screen.getByRole('button', {name: /^Copy amount: /})).toHaveTextContent('100');
		await expect
			.element(screen.getByRole('button', {name: /^Copy customer: /}))
			.toHaveTextContent('{ "name": "Jane" }');
	});

	it('should show an empty message when the scope has no variables', async ({worker}) => {
		worker.use(mockQueryVariablesEndpoint({successResponse: variablesResponse([])}));
		const screen = await renderVariables();

		await expect.element(screen.getByText('This element has no variables')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Copy variables'})).toBeDisabled();
		await expect.element(screen.getByRole('searchbox')).not.toBeInTheDocument();
	});

	it('should show a permission message when variables are forbidden', async ({worker}) => {
		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403}), {status: 403}),
			}),
		);
		const screen = await renderVariables();

		await expect.element(screen.getByText('Missing permissions to access Variables')).toBeVisible();
	});

	it('should show an error message when variables cannot be fetched', async ({worker}) => {
		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const screen = await renderVariables();

		await expect.element(screen.getByText('Variables could not be fetched')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Try again'})).toBeVisible();
	});

	it('should ask for a single instance when the selected element has several', async ({worker}) => {
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([], 3)),
			}),
		);
		const screen = await renderVariables('?elementId=user-task');

		await expect.element(screen.getByText('Select a single element instance')).toBeVisible();
	});

	it('should ask for a single instance when the selected element count is only a lower bound', async ({worker}) => {
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [createElementInstance()],
						page: {totalItems: 1, hasMoreTotalItems: true, startCursor: null, endCursor: null},
					}),
				),
			}),
		);
		const screen = await renderVariables('?elementId=user-task');

		await expect.element(screen.getByText('Select a single element instance')).toBeVisible();
	});

	it('should show an empty message for an element that has not run', async ({worker}) => {
		worker.use(
			mockQueryElementInstancesEndpoint({
				successResponse: HttpResponse.json(createQueryElementInstancesResponse([], 0)),
			}),
		);
		const screen = await renderVariables('?elementId=user-task');

		await expect.element(screen.getByText('This element has no variables')).toBeVisible();
	});

	it('should show an empty message for a placeholder instance', async () => {
		const screen = await renderVariables('?elementId=user-task&elementInstanceKey=1&isPlaceholder=true');

		await expect.element(screen.getByText('This element has no variables')).toBeVisible();
	});

	it('should scope variables to the selected element instance', async ({worker}) => {
		const elementInstance = createElementInstance({elementInstanceKey: '2251799813685299'});
		worker.use(
			mockGetElementInstanceEndpoint({successResponse: HttpResponse.json(elementInstance)}),
			mockQueryVariablesEndpoint({
				schema: z.object({filter: z.object({scopeKey: z.literal(elementInstance.elementInstanceKey)})}),
				successResponse: variablesResponse([createVariable({name: 'local'})]),
				failureResponse: variablesResponse([]),
			}),
		);
		const screen = await renderVariables(
			`?elementId=user-task&elementInstanceKey=${elementInstance.elementInstanceKey}`,
		);

		await expect.element(variableRow(screen, 'local')).toBeVisible();
	});

	it('should search variables by name', async ({worker}) => {
		worker.use(mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}));
		const screen = await renderVariables();
		await expect.element(variableRow(screen, 'amount')).toBeVisible();

		worker.use(
			mockQueryVariablesEndpoint({
				schema: z.object({filter: z.object({name: z.object({$like: z.literal('*cust*')})})}),
				successResponse: variablesResponse([]),
				failureResponse: variablesResponse([createVariable({name: 'amount'})]),
			}),
		);
		await userEvent.fill(screen.getByRole('searchbox', {name: 'Search variables by name'}), ' cust ');

		await expect.element(screen.getByText('No variables match your search')).toBeVisible();

		await expect.element(screen.getByRole('searchbox', {name: 'Search variables by name'})).toBeVisible();
	});

	it('should show an error when searching variables fails', async ({worker}) => {
		worker.use(mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}));
		const screen = await renderVariables();
		await expect.element(variableRow(screen, 'amount')).toBeVisible();

		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		await userEvent.fill(screen.getByRole('searchbox', {name: 'Search variables by name'}), 'cust');

		await expect.element(screen.getByText('Variables could not be fetched')).toBeVisible();
		await expect.element(screen.getByText('No variables match your search')).not.toBeInTheDocument();
		await expect.element(screen.getByRole('searchbox', {name: 'Search variables by name'})).toBeVisible();
	});

	it('should show and copy the full value of a truncated variable', async ({worker}) => {
		const writeText = vi.spyOn(navigator.clipboard, 'writeText').mockResolvedValue();
		onTestFinished(() => writeText.mockRestore());
		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: variablesResponse([
					createVariable({name: 'payload', value: '"abc', isTruncated: true, variableKey: '7'}),
				]),
			}),
			mockGetVariableEndpoint({
				successResponse: HttpResponse.json(createVariable({name: 'payload', value: '"abcdef"', variableKey: '7'})),
			}),
		);
		const screen = await renderVariables();

		await expect.element(screen.getByRole('button', {name: 'Copy variables'})).toBeDisabled();
		await userEvent.click(screen.getByRole('button', {name: 'Show all'}));

		const dialog = screen.getByRole('dialog', {name: 'Full value of payload'});
		await expect.element(dialog).toBeVisible();
		await userEvent.click(dialog.getByRole('button', {name: 'Close'}).first());
		await expect.element(dialog).not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: /^Copy payload: /}));

		await expect.element(screen.getByText('Copied payload to clipboard')).toBeVisible();
	});

	it('should open the full value of a variable', async ({worker}) => {
		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: variablesResponse([createVariable({name: 'amount', value: '100', variableKey: '9'})]),
			}),
			mockGetVariableEndpoint({
				successResponse: HttpResponse.json(createVariable({name: 'amount', value: '100', variableKey: '9'})),
			}),
		);
		const screen = await renderVariables();

		await userEvent.click(screen.getByRole('button', {name: 'Open'}));

		const dialog = screen.getByRole('dialog', {name: 'Full value of amount'});
		await expect.element(dialog).toBeVisible();
		await userEvent.click(dialog.getByRole('button', {name: 'Close'}).first());
		await expect.element(dialog).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: 'Open'})).toHaveFocus();
	});

	it('should notify when the full value cannot be fetched', async ({worker}) => {
		worker.use(
			mockQueryVariablesEndpoint({
				successResponse: variablesResponse([createVariable({name: 'amount', variableKey: '9'})]),
			}),
			mockGetVariableEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const screen = await renderVariables();

		await userEvent.click(screen.getByRole('button', {name: 'Open'}));

		await expect.element(screen.getByText('Failed to fetch full amount')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Open'})).toHaveFocus();
		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
	});

	describe('document variables', () => {
		const documentReference = (documentId: string, metadata?: Partial<DocumentReference['metadata']>) =>
			createDocumentReference({documentId, metadata: {fileName: `${documentId}.pdf`, ...metadata}});
		const documentListValue = JSON.stringify([
			documentReference('doc-1'),
			documentReference('doc-2'),
			documentReference('doc-3'),
		]);
		const truncatedDocumentListValue = documentListValue.slice(0, documentListValue.lastIndexOf('"documentId"'));
		const decoyVariables = [
			createVariable({name: 'nestedDecoy', value: JSON.stringify({wrapper: {'camunda.document.type': 'camunda'}})}),
			createVariable({name: 'stringDecoy', value: JSON.stringify('attach your camunda.document.type here')}),
		];
		const documentsOnlySchema = z.object({
			filter: z.object({value: z.object({$like: z.literal('*camunda.document.type*')})}),
		});

		it('should show a single document with its preview and download actions', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({
							name: 'invoice',
							value: JSON.stringify(documentReference('doc-1', {fileName: 'invoice.pdf', size: 1536})),
						}),
					]),
				}),
			);
			const screen = await renderVariables();

			const row = variableRow(screen, 'invoice');
			await expect.element(row.getByText('invoice.pdf')).toBeVisible();
			await expect.element(row.getByText('1.5 KiB')).toBeVisible();
			await expect.element(row.getByRole('button', {name: /^Preview document for /})).toBeEnabled();
			await expect
				.element(row.getByRole('link', {name: /^Download document for /}))
				.toHaveAttribute(
					'href',
					`${window.location.origin}/v2/documents/doc-1?storeId=in-memory&contentHash=sha256-xyz`,
				);
			await expect.element(row.getByRole('button', {name: 'Open'})).toBeVisible();
			await expect.element(row.getByRole('button', {name: /^View documents for variable /})).not.toBeInTheDocument();
			await expect.element(row.getByRole('button', {name: /^Copy invoice: /})).not.toBeInTheDocument();
		});

		it('should mark an expired document and disable its actions', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({
							name: 'invoice',
							value: JSON.stringify(documentReference('doc-1', {expiresAt: '2000-01-01T00:00:00.000Z'})),
						}),
					]),
				}),
			);
			const screen = await renderVariables();

			const row = variableRow(screen, 'invoice');
			await expect.element(row.getByText('Expired')).toBeVisible();
			await expect.element(row.getByRole('button', {name: /^Preview document for /})).toBeDisabled();
			await expect.element(row.getByRole('button', {name: /^Download document for /})).toBeDisabled();
		});

		it('should list the documents of a document list variable', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([createVariable({name: 'files', value: documentListValue})]),
				}),
			);
			const screen = await renderVariables();

			const row = variableRow(screen, 'files');
			await expect.element(row.getByText('3 documents', {exact: true})).toBeVisible();
			await expect.element(row.getByRole('button', {name: /^Preview document for /})).not.toBeInTheDocument();
			await expect.element(row.getByRole('link', {name: /^Download document for /})).not.toBeInTheDocument();

			await userEvent.click(row.getByRole('button', {name: /^View documents for variable /}));

			const dialog = screen.getByRole('dialog', {name: '3 documents in files'});
			await expect.element(dialog.getByRole('listitem', {name: 'doc-1.pdf'})).toBeVisible();
			await expect.element(dialog.getByRole('listitem', {name: 'doc-2.pdf'})).toBeVisible();
			await expect.element(dialog.getByRole('listitem', {name: 'doc-3.pdf'})).toBeVisible();
		});

		it('should load all documents of a truncated document list variable', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({name: 'files', value: truncatedDocumentListValue, isTruncated: true, variableKey: '5'}),
					]),
				}),
				mockGetVariableEndpoint({
					successResponse: HttpResponse.json(
						createVariable({name: 'files', value: documentListValue, variableKey: '5'}),
					),
				}),
			);
			const screen = await renderVariables();

			const row = variableRow(screen, 'files');
			await expect.element(row.getByText('2+ documents', {exact: true})).toBeVisible();

			await userEvent.click(row.getByRole('button', {name: /^View documents for variable /}));

			const dialog = screen.getByRole('dialog', {name: '3 documents in files'});
			await expect.element(dialog.getByRole('listitem', {name: 'doc-3.pdf'})).toBeVisible();
		});

		it('should keep the truncated documents when the full document list cannot be loaded', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({name: 'files', value: truncatedDocumentListValue, isTruncated: true, variableKey: '5'}),
					]),
				}),
				mockGetVariableEndpoint({
					successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
				}),
			);
			const screen = await renderVariables();

			await userEvent.click(variableRow(screen, 'files').getByRole('button', {name: /^View documents for variable /}));

			const dialog = screen.getByRole('dialog', {name: '2+ documents in files'});
			await expect
				.element(
					dialog.getByText('Failed to load the full variable value. More documents may exist for this variable.'),
				)
				.toBeVisible();
			await expect.element(dialog.getByRole('listitem', {name: 'doc-2.pdf'})).toBeVisible();
		});

		it('should render values that only mention the document marker as regular variables', async ({worker}) => {
			worker.use(mockQueryVariablesEndpoint({successResponse: variablesResponse(decoyVariables)}));
			const screen = await renderVariables();

			const row = variableRow(screen, 'nestedDecoy');
			await expect.element(row.getByRole('button', {name: /^Copy nestedDecoy: /})).toBeVisible();
			await expect.element(row.getByRole('button', {name: /^Preview document for /})).not.toBeInTheDocument();
			await expect.element(row.getByRole('button', {name: /^View documents for variable /})).not.toBeInTheDocument();
		});

		it('should filter the variables by documents', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					schema: documentsOnlySchema,
					successResponse: variablesResponse([
						createVariable({name: 'invoice', value: JSON.stringify(documentReference('doc-1'))}),
						...decoyVariables,
					]),
					failureResponse: variablesResponse([
						createVariable({name: 'amount'}),
						createVariable({name: 'invoice', value: JSON.stringify(documentReference('doc-1'))}),
					]),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'amount')).toBeVisible();
			await expect.element(screen.getByRole('radio', {name: 'All', exact: true})).toBeChecked();

			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));

			await expect.element(screen.getByRole('radio', {name: 'Documents', exact: true})).toBeChecked();
			await expect.element(variableRow(screen, 'amount')).not.toBeInTheDocument();
			await expect.element(variableRow(screen, 'invoice')).toBeVisible();
			await expect.element(variableRow(screen, 'nestedDecoy')).not.toBeInTheDocument();
			await expect.element(variableRow(screen, 'stringDecoy')).not.toBeInTheDocument();

			await userEvent.click(screen.getByRole('radio', {name: 'All', exact: true}));

			await expect.element(variableRow(screen, 'amount')).toBeVisible();
			await expect.element(variableRow(screen, 'invoice')).toBeVisible();
		});

		it('should show an empty message when there are no document variables', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					schema: documentsOnlySchema,
					successResponse: variablesResponse(decoyVariables),
					failureResponse: variablesResponse([createVariable({name: 'amount'})]),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'amount')).toBeVisible();

			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));

			await expect.element(screen.getByText('No document variables yet')).toBeVisible();
			await expect.element(variableRow(screen, 'nestedDecoy')).not.toBeInTheDocument();
		});

		it('should hide the search and document filter in modification mode', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}),
				mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			);
			const screen = await renderVariables('', {isModificationModeEnabled: true});

			await expect.element(variableRow(screen, 'amount')).toBeVisible();
			await expect.element(screen.getByRole('group', {name: 'Variable filter'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('searchbox')).not.toBeInTheDocument();
		});

		it('should render inputs for a new variable added next to a staged token', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}),
				mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
			);
			const screen = await renderVariables('', {
				isModificationModeEnabled: true,
				modifications: [addToken({elementId: 'task_1', scopeId: 'scope-1'})],
			});

			await userEvent.click(screen.getByRole('button', {name: 'Add Variable'}));

			await expect.element(screen.getByRole('textbox', {name: 'Name'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Delete'})).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Add Variable'})).toBeDisabled();
		});

		describe('staging new variables through the modification reducer', () => {
			async function startAddingVariable(worker: SetupWorker) {
				worker.use(
					mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				);
				const screen = await renderVariablesWithModificationReducer();
				await userEvent.click(screen.getByRole('button', {name: 'Start modification'}));
				await userEvent.click(screen.getByRole('button', {name: 'Add Variable'}));

				return screen;
			}

			async function fillVariable(screen: Awaited<ReturnType<typeof renderVariables>>, name: string, value: string) {
				await userEvent.fill(screen.getByRole('textbox', {name: 'Name'}), name);
				await appendToNewValue(screen.getByRole('group', {name: 'Value'}), value);
				await userEvent.tab();
			}

			it('should stage a valid name and value on blur', async ({worker}) => {
				const screen = await startAddingVariable(worker);

				await fillVariable(screen, 'foo', '1');
				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));

				const dialog = screen.getByRole('dialog', {name: 'Apply Modifications'});
				await expect.element(dialog.getByRole('row').filter({hasText: 'foo: 1'})).toBeVisible();
			});

			it('should not stage a duplicate name', async ({worker}) => {
				const screen = await startAddingVariable(worker);

				await fillVariable(screen, 'amount', '1');

				await expect.element(screen.getByText('Name should be unique')).toBeVisible();
				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				await expect
					.element(
						screen.getByRole('dialog', {name: 'Apply Modifications'}).getByText('No planned variable modifications'),
					)
					.toBeVisible();
			});

			it('should not stage an invalid value', async ({worker}) => {
				const screen = await startAddingVariable(worker);

				await fillVariable(screen, 'foo', 'abc');

				await expect.element(screen.getByText('Value has to be JSON')).toBeVisible();
				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				await expect
					.element(
						screen.getByRole('dialog', {name: 'Apply Modifications'}).getByText('No planned variable modifications'),
					)
					.toBeVisible();
			});

			it('should remove the staged variable and its fields when undoing', async ({worker}) => {
				const screen = await startAddingVariable(worker);
				await fillVariable(screen, 'foo', '1');

				await userEvent.click(screen.getByRole('button', {name: 'Undo'}));

				await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				await expect
					.element(
						screen.getByRole('dialog', {name: 'Apply Modifications'}).getByText('No planned variable modifications'),
					)
					.toBeVisible();
			});

			it('should stage an edit of an existing variable and undo it', async ({worker}) => {
				worker.use(
					mockQueryVariablesEndpoint({
						successResponse: variablesResponse([createVariable({name: 'amount', value: '100'})]),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				);
				const screen = await renderVariablesWithModificationReducer();
				await userEvent.click(screen.getByRole('button', {name: 'Start modification'}));

				const row = variableRow(screen, 'amount');
				await userEvent.click(row.getByText('100', {exact: true}));
				await expect.element(row.getByRole('textbox')).toHaveFocus();
				await userEvent.keyboard('{End}1');
				await userEvent.tab();

				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				const dialog = screen.getByRole('dialog', {name: 'Apply Modifications'});
				await expect.element(dialog.getByRole('row').filter({hasText: 'amount: 1001'})).toBeVisible();
				await userEvent.keyboard('{Escape}');

				await userEvent.click(screen.getByRole('button', {name: 'Undo'}));

				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				await expect.element(dialog.getByText('No planned variable modifications')).toBeVisible();
				await expect.element(dialog.getByRole('row').filter({hasText: 'amount'})).not.toBeInTheDocument();
			});

			it('should stage a new variable in a planned scope', async ({worker}) => {
				worker.use(
					mockQueryElementInstancesEndpoint({
						successResponse: HttpResponse.json(createQueryElementInstancesResponse()),
					}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				);
				const screen = await renderVariablesWithModificationReducer('?elementId=task_1');
				await userEvent.click(screen.getByRole('button', {name: 'Start modification'}));

				await userEvent.click(screen.getByRole('button', {name: 'Add Variable'}));
				await fillVariable(screen, 'foo', '1');

				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				const dialog = screen.getByRole('dialog', {name: 'Apply Modifications'});
				await expect.element(dialog.getByRole('row').filter({hasText: 'foo: 1'})).toBeVisible();
			});

			it('should restore staged variables when returning to a scope', async ({worker}) => {
				worker.use(
					mockQueryElementInstancesEndpoint({
						successResponse: HttpResponse.json(createQueryElementInstancesResponse()),
					}),
					mockQueryVariablesEndpoint({successResponse: variablesResponse([createVariable({name: 'amount'})])}),
					mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				);
				const screen = await renderVariablesWithModificationReducer('?elementId=task_1');
				await userEvent.click(screen.getByRole('button', {name: 'Start modification'}));
				await userEvent.click(screen.getByRole('button', {name: 'Add Variable'}));
				await fillVariable(screen, 'foo', '1');

				await userEvent.click(screen.getByRole('button', {name: 'Select process'}));
				await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
				await userEvent.click(screen.getByRole('button', {name: 'Select task'}));

				await expect.element(screen.getByRole('textbox', {name: 'Name'})).toHaveValue('foo');
				await expect.element(screen.getByRole('group', {name: 'Value'})).toHaveTextContent('1');
			});

			it('should remove the staged variable when deleting its fields', async ({worker}) => {
				const screen = await startAddingVariable(worker);
				await fillVariable(screen, 'foo', '1');

				await userEvent.click(screen.getByRole('button', {name: 'Delete'}));

				await expect.element(screen.getByRole('textbox', {name: 'Name'})).not.toBeInTheDocument();
				await userEvent.click(screen.getByRole('button', {name: 'Review Modifications'}));
				await expect
					.element(
						screen.getByRole('dialog', {name: 'Apply Modifications'}).getByText('No planned variable modifications'),
					)
					.toBeVisible();
			});
		});

		it('should stop filtering by documents when entering modification mode', async ({worker}) => {
			worker.use(
				mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				mockQueryVariablesEndpoint({
					schema: documentsOnlySchema,
					successResponse: variablesResponse([
						createVariable({name: 'invoice', value: JSON.stringify(documentReference('doc-1'))}),
					]),
					failureResponse: variablesResponse([
						createVariable({name: 'amount'}),
						createVariable({name: 'invoice', value: JSON.stringify(documentReference('doc-1'))}),
					]),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'amount')).toBeVisible();
			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));
			await expect.element(variableRow(screen, 'amount')).not.toBeInTheDocument();

			await userEvent.click(screen.getByRole('button', {name: 'Enter modification mode'}));

			await expect.element(variableRow(screen, 'amount')).toBeVisible();
			await expect.element(variableRow(screen, 'invoice')).toBeVisible();
			await expect.element(screen.getByRole('group', {name: 'Variable filter'})).not.toBeInTheDocument();
		});

		it('should keep loading document candidates when a page has no documents', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					schema: z.object({page: z.object({after: z.literal('cursor-1')})}),
					successResponse: variablesResponse([
						createVariable({name: 'invoice', value: JSON.stringify(documentReference('doc-1'))}),
					]),
					failureResponse: variablesResponse(
						Array.from({length: 50}, (_, index) =>
							createVariable({
								name: `decoy-${String(index).padStart(2, '0')}`,
								value: JSON.stringify('mentions camunda.document.type'),
								variableKey: `${index}`,
							}),
						),
						{totalItems: 50, hasMoreTotalItems: true, endCursor: 'cursor-1'},
					),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'decoy-00')).toBeVisible();

			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));

			await expect.element(variableRow(screen, 'invoice')).toBeVisible();
			await expect.element(variableRow(screen, 'decoy-00')).not.toBeInTheDocument();
			await expect.element(screen.getByText('No document variables yet')).not.toBeInTheDocument();
		});

		it('should keep loading documents while the filtered page is underfilled', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					schema: z.object({page: z.object({after: z.literal('cursor-1')})}),
					successResponse: variablesResponse([
						createVariable({name: 'second', value: JSON.stringify(documentReference('doc-2'))}),
					]),
					failureResponse: variablesResponse(
						[
							createVariable({name: 'first', value: JSON.stringify(documentReference('doc-1'))}),
							...Array.from({length: 49}, (_, index) =>
								createVariable({
									name: `decoy-${String(index).padStart(2, '0')}`,
									value: JSON.stringify('mentions camunda.document.type'),
									variableKey: `${index}`,
								}),
							),
						],
						{totalItems: 50, hasMoreTotalItems: true, endCursor: 'cursor-1'},
					),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'decoy-00')).toBeVisible();

			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));

			await expect.element(variableRow(screen, 'first')).toBeVisible();
			await expect.element(variableRow(screen, 'second')).toBeVisible();
			await expect.element(variableRow(screen, 'decoy-00')).not.toBeInTheDocument();
		});

		it('should show an error when loading more document candidates fails', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					schema: z.object({page: z.object({after: z.literal('cursor-1')})}),
					successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
					failureResponse: variablesResponse(
						Array.from({length: 50}, (_, index) =>
							createVariable({
								name: `decoy-${String(index).padStart(2, '0')}`,
								value: JSON.stringify('mentions camunda.document.type'),
								variableKey: `${index}`,
							}),
						),
						{totalItems: 50, hasMoreTotalItems: true, endCursor: 'cursor-1'},
					),
				}),
			);
			const screen = await renderVariables();
			await expect.element(variableRow(screen, 'decoy-00')).toBeVisible();

			await userEvent.click(screen.getByRole('radio', {name: 'Documents', exact: true}));

			await expect.element(screen.getByText('Variables could not be fetched')).toBeVisible();
			await expect.element(screen.getByText('No document variables yet')).not.toBeInTheDocument();
		});

		it('should not report a failed full value fetch for a complete document list', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({name: 'files', value: documentListValue, variableKey: '5'}),
					]),
				}),
				mockGetVariableEndpoint({
					successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
				}),
			);
			const screen = await renderVariables();
			const row = variableRow(screen, 'files');
			await userEvent.click(row.getByRole('button', {name: 'Open'}));
			await expect.element(screen.getByText('Failed to fetch full files')).toBeVisible();

			await userEvent.click(row.getByRole('button', {name: /^View documents for variable /}));

			const dialog = screen.getByRole('dialog', {name: '3 documents in files'});
			await expect.element(dialog.getByRole('listitem', {name: 'doc-3.pdf'})).toBeVisible();
			await expect
				.element(
					dialog.getByText('Failed to load the full variable value. More documents may exist for this variable.'),
				)
				.not.toBeInTheDocument();
		});

		it('should list the documents of a complete list instead of a previously fetched value', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({name: 'files', value: documentListValue, variableKey: '5'}),
					]),
				}),
				mockGetVariableEndpoint({
					successResponse: HttpResponse.json(
						createVariable({
							name: 'files',
							value: JSON.stringify([documentReference('old-1'), documentReference('old-2')]),
							variableKey: '5',
						}),
					),
				}),
			);
			const screen = await renderVariables();
			const row = variableRow(screen, 'files');
			await userEvent.click(row.getByRole('button', {name: 'Open'}));
			const fullValue = screen.getByRole('dialog', {name: 'Full value of files'});
			await expect.element(fullValue).toBeVisible();
			await userEvent.click(fullValue.getByRole('button', {name: 'Close'}).first());
			await expect.element(fullValue).not.toBeInTheDocument();

			await userEvent.click(row.getByRole('button', {name: /^View documents for variable /}));

			const dialog = screen.getByRole('dialog', {name: '3 documents in files'});
			await expect.element(dialog.getByRole('listitem', {name: 'doc-3.pdf'})).toBeVisible();
			await expect.element(dialog.getByRole('listitem', {name: 'old-1.pdf'})).not.toBeInTheDocument();
		});

		it('should preview a document from the variables list', async ({worker}) => {
			worker.use(
				mockQueryVariablesEndpoint({
					successResponse: variablesResponse([
						createVariable({
							name: 'invoice',
							value: JSON.stringify(documentReference('doc-pdf', {fileName: 'invoice.pdf'})),
						}),
					]),
				}),
				mockGetDocumentEndpoint({
					successResponse: new HttpResponse('%PDF-1.4', {headers: {'Content-Type': 'application/pdf'}}),
				}),
			);
			const screen = await renderVariables();

			await userEvent.click(variableRow(screen, 'invoice').getByRole('button', {name: /^Preview document for /}));

			const dialog = screen.getByRole('dialog', {name: 'Preview: invoice.pdf'});
			await expect.element(dialog.getByTitle('invoice.pdf')).toBeVisible();
			await userEvent.click(dialog.getByRole('button', {name: 'Close'}));
			await expect.element(dialog).not.toBeInTheDocument();
			await expect.element(variableRow(screen, 'invoice')).toBeVisible();
		});
	});
});
