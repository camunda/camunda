/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useQuery} from '@tanstack/react-query';
import {HttpResponse} from 'msw';
import {cleanup} from 'vitest-browser-react';
import type {ProcessInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';
import {createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {
	mockCancelProcessInstanceEndpoint,
	mockGetProcessInstanceCallHierarchyEndpoint,
	mockGetProcessInstanceEndpoint,
	mockSuspendProcessInstanceEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {authenticationStore} from '#/shared/auth/authentication.store';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';
import {ThemeProvider} from '#/shared/theme/shadcn.components/ThemeProvider';
import {ProcessInstanceContext} from '#/operate/pages/ProcessInstance/useProcessInstancePage';
import {processInstanceQuery} from '#/operate/pages/ProcessInstance/processInstance.queries';
import {ProcessInstanceOperations} from './ProcessInstanceOperations';

function renderOperations(instance: ProcessInstance) {
	function Preview() {
		const {data} = useQuery({
			...processInstanceQuery(instance.processInstanceKey),
			initialData: instance,
			staleTime: Infinity,
			refetchInterval: false,
		});
		return (
			<ThemeProvider>
				<ProcessInstanceContext
					value={{processInstanceId: instance.processInstanceKey, processInstance: data, search: {}, selection: {}}}
				>
					<ProcessInstanceOperations />
					<Notifications />
				</ProcessInstanceContext>
			</ThemeProvider>
		);
	}
	return renderWithRouter(Preview, {
		path: '/operate/processes/$processInstanceId/variables',
		initialEntry: `/operate/processes/${instance.processInstanceKey}/variables`,
	});
}

const PROCESS_INSTANCE_KEY = '2251799813685249';

function createInstance(state: ProcessInstance['state'], hasIncident = false) {
	return createProcessInstance({
		processInstanceKey: PROCESS_INSTANCE_KEY,
		state,
		hasIncident,
	});
}

function mockViewport(isCollapsed: boolean) {
	vi.spyOn(window, 'matchMedia').mockReturnValue({
		matches: isCollapsed,
		media: '',
		onchange: null,
		addEventListener: vi.fn(),
		removeEventListener: vi.fn(),
		addListener: vi.fn(),
		removeListener: vi.fn(),
		dispatchEvent: vi.fn(),
	});
}

describe('<ProcessInstanceOperations /> (DS)', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
		authenticationStore.activateSession();
		mockViewport(false);
	});

	afterEach(async () => {
		await cleanup();
		vi.useRealTimers();
		vi.restoreAllMocks();
		notificationsStore.reset();
		authenticationStore.reset();
		sessionStorage.clear();
		localStorage.clear();
	});

	it.for([
		{state: 'ACTIVE', hasIncident: true, action: 'Retry'},
		{state: 'ACTIVE', hasIncident: true, action: 'Suspend'},
		{state: 'ACTIVE', hasIncident: true, action: 'Cancel'},
		{state: 'ACTIVE', hasIncident: false, action: 'Suspend'},
		{state: 'ACTIVE', hasIncident: false, action: 'Cancel'},
		{state: 'SUSPENDED', hasIncident: false, action: 'Resume'},
		{state: 'SUSPENDED', hasIncident: false, action: 'Cancel'},
		{state: 'COMPLETED', hasIncident: false, action: 'Delete'},
		{state: 'TERMINATED', hasIncident: false, action: 'Delete'},
	] as const)('should offer $action for $state with incident=$hasIncident', async ({state, hasIncident, action}) => {
		const screen = await renderOperations(createInstance(state, hasIncident));

		await expect
			.element(screen.getByRole('button', {name: `${action} instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
			.toBeEnabled();
	});

	it.for([
		{state: 'ACTIVE', hasIncident: true, shown: 'Suspend', action: 'Resume'},
		{state: 'ACTIVE', hasIncident: true, shown: 'Suspend', action: 'Delete'},
		{state: 'ACTIVE', hasIncident: false, shown: 'Suspend', action: 'Retry'},
		{state: 'ACTIVE', hasIncident: false, shown: 'Suspend', action: 'Resume'},
		{state: 'ACTIVE', hasIncident: false, shown: 'Suspend', action: 'Delete'},
		{state: 'SUSPENDED', hasIncident: false, shown: 'Resume', action: 'Retry'},
		{state: 'SUSPENDED', hasIncident: false, shown: 'Resume', action: 'Suspend'},
		{state: 'SUSPENDED', hasIncident: false, shown: 'Resume', action: 'Delete'},
		{state: 'COMPLETED', hasIncident: false, shown: 'Delete', action: 'Retry'},
		{state: 'COMPLETED', hasIncident: false, shown: 'Delete', action: 'Suspend'},
		{state: 'COMPLETED', hasIncident: false, shown: 'Delete', action: 'Resume'},
		{state: 'COMPLETED', hasIncident: false, shown: 'Delete', action: 'Cancel'},
		{state: 'TERMINATED', hasIncident: false, shown: 'Delete', action: 'Retry'},
		{state: 'TERMINATED', hasIncident: false, shown: 'Delete', action: 'Suspend'},
		{state: 'TERMINATED', hasIncident: false, shown: 'Delete', action: 'Resume'},
		{state: 'TERMINATED', hasIncident: false, shown: 'Delete', action: 'Cancel'},
	] as const)(
		'should not offer $action for $state with incident=$hasIncident',
		async ({state, hasIncident, shown, action}) => {
			const screen = await renderOperations(createInstance(state, hasIncident));

			await expect
				.element(screen.getByRole('button', {name: `${shown} instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
				.toBeEnabled();
			await expect
				.element(screen.getByRole('button', {name: `${action} instance ${PROCESS_INSTANCE_KEY}`, exact: true}))
				.not.toBeInTheDocument();
		},
	);

	it('should offer migration for active instances only', async () => {
		const active = createInstance('ACTIVE');
		const activeScreen = await renderOperations(active);

		await expect
			.element(activeScreen.getByRole('button', {name: `Migrate instance ${active.processInstanceKey}`, exact: true}))
			.toBeEnabled();
		await cleanup();

		const completed = createInstance('COMPLETED');
		const completedScreen = await renderOperations(completed);

		await expect
			.element(
				completedScreen.getByRole('button', {name: `Migrate instance ${completed.processInstanceKey}`, exact: true}),
			)
			.not.toBeInTheDocument();
	});

	it('should show the migration helper and close it without migrating', async () => {
		const instance = createInstance('ACTIVE');
		const screen = await renderOperations(instance);

		await userEvent.click(
			screen.getByRole('button', {name: `Migrate instance ${instance.processInstanceKey}`, exact: true}),
		);
		await expect.element(screen.getByRole('dialog', {name: 'Migrate process instance versions'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Cancel'}));

		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
	});

	it('should show the lifecycle of a suspend operation', async ({worker}) => {
		const instance = createInstance('ACTIVE');
		worker.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json({...instance, state: 'SUSPENDED'})}),
		);
		const screen = await renderOperations(instance);

		await userEvent.click(
			screen.getByRole('button', {name: `Suspend instance ${instance.processInstanceKey}`, exact: true}),
		);

		await expect.element(screen.getByText('Instance suspended')).toBeVisible();
		await expect
			.element(screen.getByRole('button', {name: `Resume instance ${instance.processInstanceKey}`, exact: true}))
			.toBeEnabled();
	});

	it('should only cancel after the confirmation', async ({worker}) => {
		const instance = createInstance('ACTIVE');
		worker.use(mockGetProcessInstanceCallHierarchyEndpoint({successResponse: HttpResponse.json([])}));
		const screen = await renderOperations(instance);

		await userEvent.click(
			screen.getByRole('button', {name: `Cancel instance ${instance.processInstanceKey}`, exact: true}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Cancel', exact: true}));
		await expect.element(screen.getByRole('button', {name: 'Apply'})).not.toBeInTheDocument();

		worker.use(
			mockCancelProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json({...instance, state: 'TERMINATED'})}),
		);
		await userEvent.click(
			screen.getByRole('button', {name: `Cancel instance ${instance.processInstanceKey}`, exact: true}),
		);
		await userEvent.click(screen.getByRole('button', {name: 'Apply'}));

		await expect.element(screen.getByText('Instance is scheduled for cancellation')).toBeVisible();
	});

	it('should collapse running instance actions into a menu', async () => {
		mockViewport(true);
		const instance = createInstance('ACTIVE', true);
		const screen = await renderOperations(instance);

		await userEvent.click(screen.getByRole('button', {name: 'Actions'}));

		await expect.element(screen.getByRole('menuitem', {name: 'Retry'})).toBeEnabled();
		await expect.element(screen.getByRole('menuitem', {name: 'Suspend'})).toBeEnabled();
		await expect.element(screen.getByRole('menuitem', {name: 'Cancel'})).toBeEnabled();
		await expect.element(screen.getByRole('menuitem', {name: 'Migrate'})).toBeEnabled();
		await userEvent.keyboard('{Escape}');
		await expect.element(screen.getByRole('button', {name: 'Actions'})).toHaveFocus();
	});

	it('should keep the live region in the collapsed menu layout while an operation runs', async ({worker}) => {
		mockViewport(true);
		const instance = createInstance('ACTIVE');
		worker.use(
			mockSuspendProcessInstanceEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json({...instance, state: 'SUSPENDED'})}),
		);
		const screen = await renderOperations(instance);

		await expect.element(screen.getByRole('status')).toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: 'Actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Suspend'}));

		await expect.element(screen.getByText('Instance suspended')).toBeVisible();
	});

	it('should show the failed state and an error notification when an operation fails', async ({worker}) => {
		mockViewport(true);
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const instance = createInstance('ACTIVE');
		worker.use(
			mockSuspendProcessInstanceEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 500}), {status: 500}),
			}),
		);
		const screen = await renderOperations(instance);

		await userEvent.click(screen.getByRole('button', {name: 'Actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Suspend'}));

		await expect.element(screen.getByText('Failed', {exact: true})).toBeVisible();
		await expect.element(screen.getByText('Failed to suspend process instance')).toBeVisible();
	});

	it('should keep the delete button visible for finished instances when collapsed', async () => {
		mockViewport(true);
		const instance = createInstance('COMPLETED');
		const screen = await renderOperations(instance);

		await expect
			.element(screen.getByRole('button', {name: `Delete instance ${instance.processInstanceKey}`, exact: true}))
			.toBeEnabled();
		await expect.element(screen.getByRole('button', {name: 'Actions'})).not.toBeInTheDocument();
	});
});
