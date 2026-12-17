/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, describe, expect, vi} from 'vitest';
import {userEvent, type Locator} from 'vitest/browser';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {Toaster, toast} from '@camunda/design-system';
import {queryProcessInstancesRequestBodySchema, type ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockDeleteResourceEndpoint,
	mockGetBatchOperationEndpoint,
	mockGetProcessDefinitionEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockResumeProcessDefinitionsEndpoint,
	mockSuspendProcessDefinitionsEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createBatchOperation} from '#/shared-test-modules/api-mocks/batch-operations';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {clearSessionState, storeSessionState} from '#/shared/browser-storage/session-storage';

storeSessionState('enabledFeatureFlags', ['processDefinitionSuspension']);
const {ProcessOperations} = await import('./ProcessOperations');
clearSessionState('enabledFeatureFlags');

const DEFINITION = createProcessDefinition({
	name: 'Order Process',
	processDefinitionId: 'order-process',
	processDefinitionKey: '2251799813685279',
	version: 2,
});
const VERSION_1 = {...DEFINITION, processDefinitionKey: '2251799813685111', version: 1} satisfies ProcessDefinition;
const SUSPENDED_DEFINITION = {...DEFINITION, state: 'SUSPENDED'} satisfies ProcessDefinition;
const DELETED_DEFINITION = {...DEFINITION, state: 'DELETED'} satisfies ProcessDefinition;
const SUSPEND_ACTION_NAME = 'Suspend Process Definition "Order Process - Version 2"';
const RESUME_ACTION_NAME = 'Resume Process Definition "Order Process - Version 2"';
const DELETE_ACTION_NAME = 'Delete Process Definition "Order Process - Version 2"';
const DELETE_WITH_RUNNING_INSTANCES = 'Delete. Only process definitions without running instances can be deleted.';
const BATCH_OPERATION_KEY = '2251799813685999';

function mockDefinitionVersions(items: ProcessDefinition[]) {
	return mockQueryProcessDefinitionsEndpoint({
		schema: z.object({filter: z.object({processDefinitionId: z.object({$eq: z.literal('order-process')})})}),
		successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items})),
		failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
	});
}

function mockRunningInstancesCount(totalItems: number) {
	return mockQueryProcessInstancesEndpoint({
		schema: queryProcessInstancesRequestBodySchema.refine(
			({filter, page}) =>
				JSON.stringify(filter) ===
					JSON.stringify({
						processDefinitionKey: {$eq: DEFINITION.processDefinitionKey},
						$or: [{state: {$in: ['ACTIVE', 'SUSPENDED']}}, {hasIncident: true}],
					}) && page?.limit === 0,
		),
		successResponse: HttpResponse.json(createQueryProcessInstancesResponse({page: {totalItems}})),
		failureResponse: new HttpResponse(null, {status: 400}),
	});
}

function suspensionRequestSchema(includeProcessInstances: boolean) {
	return z.strictObject({
		processDefinitionKey: z.literal(DEFINITION.processDefinitionKey),
		includeProcessInstances: z.literal(includeProcessInstances),
	});
}

function suspensionResponse(
	outcome: 'SUSPENDED' | 'RESUMED' | 'ALREADY_RESUMED',
	batchOperationKey: string | null = null,
) {
	return HttpResponse.json({
		processDefinitions: [{processDefinitionKey: DEFINITION.processDefinitionKey, processDefinitionVersion: 2, outcome}],
		batchOperationKey,
	});
}

const OperationsPage: React.FC<{definition: ProcessDefinition}> = ({definition}) => (
	<>
		<ProcessOperations definition={definition} />
		<Toaster />
		<Notifications />
	</>
);

function renderOperations(definition: ProcessDefinition = DEFINITION) {
	return renderWithRouter(() => <OperationsPage definition={definition} />, {
		path: '/operate-preview/processes',
		initialEntry: '/operate-preview/processes?process=order-process&version=2',
	});
}

describe('<ProcessOperations /> (design system) definition suspension', () => {
	afterEach(() => {
		vi.useRealTimers();
		notificationsStore.reset();
		toast.dismiss();
	});

	it('should report a suspension once the version shows as suspended', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION, VERSION_1]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(false),
				successResponse: suspensionResponse('SUSPENDED'),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
		);
		const screen = await renderOperations();

		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await expect
			.element(
				dialog.getByText(
					'No new process instances can be started from "Order Process - Version 2" while it is suspended.',
				),
			)
			.toBeVisible();
		await expect
			.element(dialog.getByRole('checkbox', {name: 'Also suspend the running process instances of this version'}))
			.not.toBeChecked();
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Version 1 is now the latest active version', {exact: true})).toBeVisible();
	});

	it('should mark a suspended version and report its resumption', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION, VERSION_1]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(false),
				successResponse: suspensionResponse('RESUMED'),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await expect.element(screen.getByText('Suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('button', {name: RESUME_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true}));

		await expect.element(screen.getByText('Version 2 resumed', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Version 2 is now the latest active version', {exact: true})).toBeVisible();
	});

	it('should explain the suspended badge on keyboard focus', async ({worker}) => {
		worker.use(mockDefinitionVersions([SUSPENDED_DEFINITION]), mockRunningInstancesCount(0));
		const screen = await renderOperations(SUSPENDED_DEFINITION);

		await expect.element(screen.getByText('Suspended', {exact: true})).toBeVisible();
		await userEvent.tab();

		await expect.element(screen.getByText('Suspended', {exact: true})).toHaveFocus();
		await expect
			.element(
				screen.getByRole('tooltip', {
					name: 'This process definition is suspended. No new process instances can be started from it until it is resumed.',
				}),
			)
			.toBeVisible();
	});

	it('should not offer suspension for a deleted version', async ({worker}) => {
		worker.use(mockDefinitionVersions([DELETED_DEFINITION]), mockRunningInstancesCount(0));
		const screen = await renderOperations(DELETED_DEFINITION);

		await expect.element(screen.getByText('Deleted', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).not.toBeInTheDocument();
		await expect.element(screen.getByRole('button', {name: RESUME_ACTION_NAME})).not.toBeInTheDocument();
	});

	it.for([
		{name: 'Escape', close: () => userEvent.keyboard('{Escape}')},
		{name: 'Cancel', close: (dialog: Locator) => userEvent.click(dialog.getByRole('button', {name: 'Cancel'}))},
	])('should close without a request and return focus on $name', async ({close}, {worker}) => {
		worker.use(mockDefinitionVersions([DEFINITION]), mockRunningInstancesCount(0));
		const screen = await renderOperations();
		const suspendButton = screen.getByRole('button', {name: SUSPEND_ACTION_NAME});

		await userEvent.click(suspendButton);
		const dialog = screen.getByRole('dialog');
		await expect.element(dialog).toBeVisible();
		await close(dialog);

		await expect.element(dialog).not.toBeInTheDocument();
		await expect.element(suspendButton).toHaveFocus();
		await expect.element(suspendButton).toBeEnabled();
	});

	it('should disable Delete while suspending the definition', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({successResponse: suspensionResponse('SUSPENDED'), delay: 'infinite'}),
		);
		const screen = await renderOperations();

		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByRole('status')).toHaveTextContent('Updating process definition');
		await expect.element(screen.getByRole('button', {name: SUSPEND_ACTION_NAME})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeDisabled();
	});

	it.for([
		{definition: DEFINITION, action: SUSPEND_ACTION_NAME},
		{definition: SUSPENDED_DEFINITION, action: RESUME_ACTION_NAME},
	])('should disable $action while deleting the definition', async ({definition, action}, {worker}) => {
		worker.use(
			mockDefinitionVersions([definition]),
			mockRunningInstancesCount(0),
			mockDeleteResourceEndpoint({
				successResponse: HttpResponse.json({resourceKey: DEFINITION.processDefinitionKey, batchOperation: null}),
				delay: 'infinite',
			}),
		);
		const screen = await renderOperations(definition);

		await expect.element(screen.getByRole('button', {name: action})).toBeEnabled();
		await userEvent.click(screen.getByRole('button', {name: DELETE_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Yes, I confirm I want to delete this process definition.'));
		await userEvent.click(dialog.getByRole('button', {name: 'Delete', exact: true}));

		await expect.element(screen.getByRole('status')).toHaveTextContent('Deleting process definition');
		await expect.element(screen.getByRole('button', {name: action})).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeDisabled();
	});

	it('should explain a rejected resumption and let the user retry', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([SUSPENDED_DEFINITION]),
			mockRunningInstancesCount(0),
			mockResumeProcessDefinitionsEndpoint({successResponse: new HttpResponse(null, {status: 403})}),
		);
		const screen = await renderOperations(SUSPENDED_DEFINITION);
		const resume = screen.getByRole('button', {name: RESUME_ACTION_NAME});
		const confirm = screen.getByRole('dialog').getByRole('button', {name: 'Resume', exact: true});
		await userEvent.click(resume);
		await userEvent.click(confirm);

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByText('Contact the administrator if you need access.')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();

		worker.use(
			mockResumeProcessDefinitionsEndpoint({successResponse: suspensionResponse('ALREADY_RESUMED')}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
		);
		await userEvent.click(resume);
		await userEvent.click(confirm);

		await expect.element(screen.getByText('Version 2 was already active')).toBeVisible();
	});

	it('should offer batch details when the accepted suspension is not visible yet', async ({worker}) => {
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(0),
			mockSuspendProcessDefinitionsEndpoint({successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY)}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(DEFINITION)}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY})),
			}),
		);
		const screen = await renderOperations();
		const suspend = screen.getByRole('button', {name: SUSPEND_ACTION_NAME});
		await userEvent.click(suspend);
		const dialog = screen.getByRole('dialog');
		await userEvent.click(
			dialog.getByRole('checkbox', {name: 'Also suspend the running process instances of this version'}),
		);
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));
		vi.setTimerTickMode('nextTimerAsync');

		const warning = screen.getByRole('listitem').filter({hasText: 'The change to version 2 is not visible yet'});
		await expect
			.element(warning.getByText('The request was accepted. Refresh the page in a moment to see the updated state.'))
			.toBeVisible();
		await expect.element(suspend).toBeEnabled();
		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
		await userEvent.click(warning.getByRole('button', {name: 'Go to operation details'}));
		expect(screen.router.state.location.pathname).toBe(`/operate-preview/batch-operations/${BATCH_OPERATION_KEY}`);
	});

	it('should allow Delete once the instance suspension batch completes with a fresh zero count', async ({worker}) => {
		vi.useFakeTimers({toFake: ['setInterval', 'clearInterval']});
		worker.use(
			mockDefinitionVersions([DEFINITION]),
			mockRunningInstancesCount(1),
			mockSuspendProcessDefinitionsEndpoint({
				schema: suspensionRequestSchema(true),
				successResponse: suspensionResponse('SUSPENDED', BATCH_OPERATION_KEY),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockGetProcessDefinitionEndpoint({successResponse: HttpResponse.json(SUSPENDED_DEFINITION)}),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(
					createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY, state: 'ACTIVE', endDate: null}),
				),
			}),
		);
		const screen = await renderOperations();

		const unavailableDelete = screen.getByRole('button', {name: DELETE_WITH_RUNNING_INSTANCES});
		await expect.element(unavailableDelete).toBeDisabled();
		await userEvent.click(screen.getByRole('button', {name: SUSPEND_ACTION_NAME}));
		const dialog = screen.getByRole('dialog');
		await userEvent.click(dialog.getByText('Also suspend the running process instances of this version'));
		await userEvent.click(dialog.getByRole('button', {name: 'Suspend', exact: true}));

		await expect.element(screen.getByText('Version 2 suspended', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('No version of this process is active', {exact: true})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Go to operation details'})).toBeVisible();
		await expect.element(unavailableDelete).toBeDisabled();

		worker.use(
			mockRunningInstancesCount(0),
			mockGetBatchOperationEndpoint({
				successResponse: HttpResponse.json(createBatchOperation({batchOperationKey: BATCH_OPERATION_KEY})),
			}),
		);
		vi.setTimerTickMode('nextTimerAsync');

		await expect.element(screen.getByRole('button', {name: DELETE_ACTION_NAME})).toBeEnabled();
	});
});
