/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {useSearch} from '@tanstack/react-router';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {queryProcessDefinitionsRequestBodySchema, type ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {
	mockDeleteResourceEndpoint,
	mockGetProcessDefinitionStatisticsEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createGetProcessDefinitionStatisticsResponse} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createQueryProcessInstancesResponse} from '#/shared-test-modules/api-mocks/process-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {Processes} from './Processes';
import {processesSearchSchema} from './processesFilter';
import {registerElementFilterTests} from '../../../../test/fixtures/operate/elementFilterTestCases';

const PROCESS_DEFINITIONS = HttpResponse.json(
	createQueryProcessDefinitionsResponse({
		items: [
			createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
			createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 1}),
			createProcessDefinition({name: 'Payment Process', processDefinitionId: 'payment-process', version: 1}),
		],
	}),
);

type RenderProps = {
	process?: string;
	version?: number;
	elementId?: string;
	active?: boolean;
	incidents?: boolean;
	completed?: boolean;
	canceled?: boolean;
	suspended?: boolean;
};

function renderPage(props?: RenderProps) {
	return renderWithRouter(
		() => (
			<Processes
				process={props?.process}
				version={props?.version}
				elementId={props?.elementId}
				active={props?.active ?? true}
				incidents={props?.incidents ?? true}
				suspended={props?.suspended ?? true}
				completed={props?.completed ?? false}
				canceled={props?.canceled ?? false}
			/>
		),
		{path: '/operate/processes'},
	);
}

const EMPTY_PROCESS_INSTANCES = HttpResponse.json(createQueryProcessInstancesResponse());

registerElementFilterTests();

describe('<Processes />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should render the filter sections', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByText('Instances States')).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toBeVisible();
		await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).toBeVisible();
		await expect.element(screen.getByRole('checkbox', {name: 'Finished Instances'})).toBeVisible();
	});

	it('should disable the version dropdown until a process is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage();

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toBeDisabled();
		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
	});

	it('should enable the version dropdown once a process is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage({process: 'order-process'});

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).not.toBeDisabled();
	});

	it('should disable the element combobox while the selected definition XML loads', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML), delay: 'infinite'}),
		);

		const screen = await renderPage({process: 'order-process', version: 1});

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toBeEnabled();
		await expect.element(screen.getByRole('combobox', {name: 'Element'})).toBeDisabled();
	});

	it('should enable the element combobox after the selected definition XML loads', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderPage({process: 'order-process', version: 1});

		await expect.element(screen.getByRole('combobox', {name: 'Element'})).toBeEnabled();
	});

	it('should preselect the latest version and reset elementId when a process is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderPage({process: 'payment-process', version: 1, elementId: 'some-element'});

		// force: the FiltersPanel Container is absolutely positioned (verbatim legacy port) and
		// overlaps the header/footer outside the full app shell's height constraints in this isolated render.
		// Type + Enter instead of clicking the popover option, which sits behind the same overlap.
		const nameCombobox = screen.getByRole('combobox', {name: 'Name'});
		await nameCombobox.click({force: true});
		await nameCombobox.fill('Order Process');
		await userEvent.keyboard('{Enter}');

		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
		await expect.poll(getSearch).toMatchObject({process: 'order-process', version: 2});
		expect(getSearch().elementId).toBeUndefined();
	});

	it('should offer only the existing version for a single-version process', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
		);

		const screen = await renderPage({process: 'payment-process', version: 1});

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('1');
		await screen.getByRole('combobox', {name: 'Name'}).fill('Payment Process');
		await userEvent.keyboard('{Tab}{ArrowDown}');

		await expect.element(screen.getByRole('option', {name: '1'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'All versions'})).not.toBeInTheDocument();
	});

	it('should mark deleted versions in the version filter', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								version: 1,
								state: 'DELETED',
							}),
						],
					}),
				),
			}),
		);

		const screen = await renderPage({process: 'order-process'});
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '2', exact: true})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1 (Deleted)'})).toBeVisible();
	});

	it('should mark suspended versions and the latest active version in the version filter', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								version: 3,
								state: 'SUSPENDED',
							}),
							createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 2}),
							createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process', version: 1}),
						],
					}),
				),
			}),
		);

		const screen = await renderPage({process: 'order-process'});
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '3 (Suspended)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '2 (Latest active)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1', exact: true})).toBeVisible();
	});

	it('should narrow the process and version options to suspended definitions', async ({worker}) => {
		const suspendedOrderVersion = createProcessDefinition({
			name: 'Order Process',
			processDefinitionId: 'order-process',
			processDefinitionKey: '2251799813685002',
			version: 2,
			state: 'SUSPENDED',
		});
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
			mockGetProcessDefinitionStatisticsEndpoint({
				successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
			}),
			mockQueryProcessDefinitionsEndpoint({
				schema: z.object({filter: z.object({state: z.literal('SUSPENDED')})}),
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: [suspendedOrderVersion]})),
				failureResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								processDefinitionKey: '2251799813685003',
								version: 3,
							}),
							suspendedOrderVersion,
							createProcessDefinition({
								name: 'Payment Process',
								processDefinitionId: 'payment-process',
								processDefinitionKey: '2251799813685009',
							}),
						],
					}),
				),
			}),
		);
		const screen = await renderWithRouter(
			() => <Processes {...processesSearchSchema.parse(useSearch({strict: false}))} />,
			{path: '/operate/processes', initialEntry: '/operate/processes?active=true&incidents=true&suspended=true'},
		);

		await userEvent.click(screen.getByText('Suspended definitions only', {exact: true}));
		await userEvent.click(screen.getByRole('combobox', {name: 'Name'}));
		await expect.element(screen.getByRole('option', {name: 'Order Process'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Payment Process'})).not.toBeInTheDocument();
		await userEvent.click(screen.getByRole('option', {name: 'Order Process'}));
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '2 (Suspended)'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '3', exact: true})).not.toBeInTheDocument();
	});

	it('should not mark a version as deleted while it is still deployed for another tenant', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								version: 2,
								tenantId: 'tenant-a',
							}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								version: 1,
								tenantId: 'tenant-a',
								state: 'DELETED',
							}),
							createProcessDefinition({
								name: 'Order Process',
								processDefinitionId: 'order-process',
								version: 1,
								tenantId: 'tenant-b',
							}),
						],
					}),
				),
			}),
		);

		const screen = await renderPage({process: 'order-process'});
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '1', exact: true})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: '1 (Deleted)'})).not.toBeInTheDocument();
	});

	it('should list the process names when the reported total overestimates the definitions', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				once: true,
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({name: 'Payment Process', processDefinitionId: 'payment-process'})],
						page: {totalItems: 5, endCursor: 'next-page'},
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({page: {totalItems: 5}})),
			}),
		);

		const screen = await renderPage();
		await screen.getByRole('combobox', {name: 'Name'}).click({force: true});

		await expect.element(screen.getByRole('option', {name: 'Payment Process'})).toBeVisible();
	});

	it('should list the latest process versions of every page sorted by name', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({
				once: true,
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({name: 'Payment Process', processDefinitionId: 'payment-process'})],
						page: {totalItems: 2, endCursor: 'next-page'},
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({
				schema: z.object({
					filter: z.object({isLatestVersion: z.literal(true)}),
					page: z.object({after: z.literal('next-page')}),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({name: 'Order Process', processDefinitionId: 'order-process'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);

		const screen = await renderPage();
		await screen.getByRole('combobox', {name: 'Name'}).click({force: true});

		await expect.element(screen.getByRole('option').nth(0)).toHaveTextContent('Order Process');
		await expect.element(screen.getByRole('option').nth(1)).toHaveTextContent('Payment Process');
	});

	it('should only list the processes matching the typed name', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage();
		const nameCombobox = screen.getByRole('combobox', {name: 'Name'});
		await nameCombobox.click({force: true});
		await nameCombobox.fill('pay');

		await expect.element(screen.getByRole('option', {name: 'Payment Process'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'Order Process'})).not.toBeInTheDocument();
	});

	it('should list no processes when the typed name matches none', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage();
		const nameCombobox = screen.getByRole('combobox', {name: 'Name'});
		await nameCombobox.click({force: true});
		await nameCombobox.fill('zzqx');

		await expect.element(screen.getByRole('option')).not.toBeInTheDocument();
	});

	it('should navigate resetting elementId when a version is selected', async ({worker}) => {
		worker.use(
			mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
			mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
		);

		const screen = await renderPage({process: 'order-process', elementId: 'some-element'});

		// The FiltersPanel Container is absolutely positioned (verbatim legacy port) and overlaps
		// the header/footer outside the full app shell's height constraints in this isolated render,
		// so a real click on the Version toggle hits the overlapping footer instead. Reach it via
		// keyboard focus from the Name field instead, which `fill` focuses directly regardless of the overlap.
		await screen.getByRole('combobox', {name: 'Name'}).fill('Order Process');
		await userEvent.keyboard('{Tab}{ArrowDown}{ArrowDown}{Enter}');

		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
		await expect.poll(getSearch).toMatchObject({version: 2});
		expect(getSearch().elementId).toBeUndefined();
	});

	describe('parent checkbox derivation', () => {
		it('shows the running checkbox checked when both active and incidents are true', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({active: true, incidents: true});

			await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).toBeChecked();
		});

		it('shows the running checkbox indeterminate when only one of active/incidents is true', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({active: true, incidents: false});

			await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).toBePartiallyChecked();
		});

		it('shows the finished checkbox checked when both completed and canceled are true', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({completed: true, canceled: true});

			await expect.element(screen.getByRole('checkbox', {name: 'Finished Instances'})).toBeChecked();
		});

		it('shows the finished checkbox indeterminate when only one of completed/canceled is true', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({completed: true, canceled: false});

			await expect.element(screen.getByRole('checkbox', {name: 'Finished Instances'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Finished Instances'})).toBePartiallyChecked();
		});

		it('shows the running checkbox indeterminate when suspended alone differs from active/incidents', async ({
			worker,
		}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({active: true, incidents: true, suspended: false});

			await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Running Instances'})).toBePartiallyChecked();
		});
	});

	describe('suspended filter', () => {
		it('defaults to visible and checked', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage();

			await expect.element(screen.getByRole('checkbox', {name: 'Suspended'})).toBeChecked();
			await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
		});

		it('updates the URL search state when toggled', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage();
			const suspendedCheckbox = screen.getByRole('checkbox', {name: 'Suspended'});
			await expect.element(suspendedCheckbox).toBeChecked();
			await userEvent.click(screen.getByTestId('expanded-panel').getByText('Suspended'));

			const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
			await expect.poll(getSearch).toMatchObject({suspended: false});
		});
	});

	describe('reset button', () => {
		it('is disabled at the default filter state', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage();

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).toBeDisabled();
		});

		it('is enabled once a process is selected', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({process: 'order-process'});

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).not.toBeDisabled();
		});

		it('is enabled once a non-default instance state checkbox is set', async ({worker}) => {
			worker.use(
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockQueryProcessDefinitionsEndpoint({successResponse: PROCESS_DEFINITIONS}),
			);

			const screen = await renderPage({completed: true});

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).not.toBeDisabled();
		});
	});

	describe('definition deletion', () => {
		const definition = createProcessDefinition({
			name: 'Order Process',
			processDefinitionId: 'order-process',
			version: 2,
		});

		function mockSelectedDefinition(selected: ProcessDefinition) {
			return mockQueryProcessDefinitionsEndpoint({
				schema: queryProcessDefinitionsRequestBodySchema.refine((body) => body.filter?.state !== 'DRAINING'),
				successResponse: HttpResponse.json(createQueryProcessDefinitionsResponse({items: [selected]})),
				failureResponse: HttpResponse.json(createQueryProcessDefinitionsResponse()),
			});
		}

		afterEach(() => notificationsStore.reset());

		it('should show the deleted definition once its deletion is created', async ({worker}) => {
			worker.use(
				mockSelectedDefinition(definition),
				mockQueryProcessInstancesEndpoint({successResponse: EMPTY_PROCESS_INSTANCES}),
				mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text('')}),
				mockGetProcessDefinitionStatisticsEndpoint({
					successResponse: HttpResponse.json(createGetProcessDefinitionStatisticsResponse([])),
				}),
				mockDeleteResourceEndpoint({
					successResponse: HttpResponse.json({resourceKey: definition.processDefinitionKey, batchOperation: null}),
				}),
			);
			const screen = await renderWithRouter(
				() => (
					<>
						<Processes
							process="order-process"
							version={2}
							active
							incidents
							suspended
							completed={false}
							canceled={false}
						/>
						<Notifications />
					</>
				),
				{path: '/operate/processes'},
			);

			await userEvent.click(
				screen.getByRole('button', {name: 'Delete Process Definition "Order Process - Version 2"'}),
			);
			await userEvent.click(screen.getByText('Yes, I confirm I want to delete this process definition.'));
			worker.use(mockSelectedDefinition({...definition, state: 'DELETED'}));
			await userEvent.click(screen.getByRole('button', {name: 'Delete', exact: true}));

			await expect.element(screen.getByText('Operation created', {exact: true})).toBeVisible();
			await expect.element(screen.getByText('Deleted', {exact: true})).toBeVisible();
			await expect
				.element(screen.getByRole('button', {name: 'Delete Process Definition History "Order Process - Version 2"'}))
				.toBeEnabled();
		});
	});
});
