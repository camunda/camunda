/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {cleanup} from 'vitest-browser-react';
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {useParams, useRouterState} from '@tanstack/react-router';
import type {Incident, ProcessInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetElementInstanceEndpoint,
	mockGetIncidentEndpoint,
	mockGetProcessDefinitionXmlEndpoint,
	mockQueryDecisionInstancesEndpoint,
	mockQueryElementInstanceIncidentsEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryProcessInstancesEndpoint,
	mockResolveIncidentEndpoint,
	mockUpdateJobEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createIncident} from '#/shared-test-modules/api-mocks/incidents';
import {createElementInstance} from '#/shared-test-modules/api-mocks/element-instances';
import {
	createProcessInstance,
	createQueryProcessInstancesResponse,
} from '#/shared-test-modules/api-mocks/process-instances';
import {
	createDecisionInstance,
	createQueryDecisionInstancesResponse,
} from '#/shared-test-modules/api-mocks/decision-instances';
import {BPMN_XML} from '#/shared-test-modules/api-mocks/process-definition-xmls';
import {createPaginatedResponse, createProblemDetails} from '#/shared-test-modules/api-mocks/shared';
import {storeSessionState} from '#/shared/browser-storage/session-storage';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {Toaster} from '@camunda/design-system';
import {ProcessInstancePageProvider} from '../ProcessInstancePageProvider';
import {IncidentsTab} from './IncidentsTab';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {Notifications} from '#/shared/notifications/shadcn.components/Notifications';

const PROCESS_INSTANCE_ID = '2251799813685280';
const ELEMENT_INSTANCE_KEY = '2251799813685281';

beforeEach(() => {
	storeSessionState('clientConfig', createSystemConfiguration());
});

afterEach(async () => {
	await cleanup();
});

function incidentsResponse(items: Incident[]) {
	return HttpResponse.json(
		createPaginatedResponse({
			items,
			page: {totalItems: items.length, startCursor: null, endCursor: null, hasMoreTotalItems: false},
		}),
	);
}

const serverError = () => HttpResponse.json(createProblemDetails({status: 500}), {status: 500});

function enrichment() {
	return [
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(BPMN_XML)}),
		mockQueryProcessInstancesEndpoint({successResponse: HttpResponse.json(createQueryProcessInstancesResponse())}),
		mockQueryDecisionInstancesEndpoint({successResponse: HttpResponse.json(createQueryDecisionInstancesResponse())}),
	];
}

function incidentRow(screen: Awaited<ReturnType<typeof renderIncidents>>, errorMessage: string) {
	return screen.getByRole('row').filter({hasText: errorMessage});
}

function renderIncidents(search = '', processInstance: Partial<ProcessInstance> = {}) {
	function Incidents() {
		const routeSearch = useRouterState({select: (state) => state.location.search});
		const {processInstanceId = PROCESS_INSTANCE_ID} = useParams({strict: false});
		return (
			<div style={{height: '400px', display: 'flex', flexDirection: 'column'}}>
				<ProcessInstancePageProvider
					processInstanceId={processInstanceId}
					processInstance={createProcessInstance({
						processInstanceKey: processInstanceId,
						hasIncident: true,
						...processInstance,
					})}
					search={processInstanceSearchSchema.parse(routeSearch)}
				>
					<IncidentsTab />
				</ProcessInstancePageProvider>
				<Notifications />
				<Toaster />
			</div>
		);
	}

	return renderWithRouter(Incidents, {
		path: '/operate/processes/$processInstanceId/incidents',
		initialEntry: `/operate/processes/${PROCESS_INSTANCE_ID}/incidents${search}`,
	});
}

describe('<IncidentsTab /> (design system)', () => {
	it('should show the active process instance incidents, newest first', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				schema: z.object({
					filter: z.object({state: z.literal('ACTIVE')}),
					sort: z.tuple([z.object({field: z.literal('creationTime'), order: z.literal('DESC')})]),
				}),
				successResponse: incidentsResponse([createIncident()]),
				failureResponse: serverError(),
			}),
		);
		const screen = await renderIncidents();

		const row = incidentRow(screen, 'No more retries left.');
		await expect.element(row).toBeVisible();
		await expect.element(row.getByRole('cell', {name: 'Job: No retries left.'})).toBeVisible();
		await expect.element(row.getByRole('cell', {name: 'Review invoice'})).toBeVisible();
		await expect.element(screen.getByText(/1 result/)).toBeVisible();
	});

	it('should filter the incidents by error type and reset the filter', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				schema: z.object({filter: z.object({errorType: z.object({$in: z.tuple([z.literal('IO_MAPPING_ERROR')])})})}),
				successResponse: incidentsResponse([
					createIncident({incidentKey: '2', errorType: 'IO_MAPPING_ERROR', errorMessage: 'Mapping failed'}),
				]),
				failureResponse: incidentsResponse([createIncident()]),
			}),
		);
		const screen = await renderIncidents();
		await expect.element(incidentRow(screen, 'No more retries left.')).toBeVisible();

		await userEvent.click(screen.getByRole('combobox', {name: 'Filter by Incident Type'}));
		await userEvent.click(screen.getByRole('option', {name: 'IO mapping error.'}));

		await expect.element(incidentRow(screen, 'Mapping failed')).toBeVisible();
		await expect.element(incidentRow(screen, 'No more retries left.')).not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: 'Reset Filters'}));

		await expect.element(incidentRow(screen, 'No more retries left.')).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Reset Filters'})).toBeDisabled();
	});

	it('should query the incidents of the selected element instance', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({elementId: 'task-1', elementInstanceKey: ELEMENT_INSTANCE_KEY, hasIncident: true}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: serverError()}),
			mockQueryElementInstanceIncidentsEndpoint({
				schema: z.object({filter: z.object({state: z.literal('ACTIVE'), elementId: z.literal('task-1')})}),
				successResponse: incidentsResponse([createIncident({errorMessage: 'Selected element failed'})]),
				failureResponse: serverError(),
			}),
		);
		const screen = await renderIncidents(`?elementId=task-1&elementInstanceKey=${ELEMENT_INSTANCE_KEY}`);

		await expect.element(incidentRow(screen, 'Selected element failed')).toBeVisible();
	});

	it('should link incidents to the decision and called instance that caused them', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: incidentsResponse([
					createIncident({
						incidentKey: '1',
						errorType: 'DECISION_EVALUATION_ERROR',
						elementId: 'decide',
						elementInstanceKey: '7001',
					}),
					createIncident({incidentKey: '2', processInstanceKey: '9001', elementId: 'child-task'}),
					createIncident({
						incidentKey: '3',
						processInstanceKey: '9001',
						errorType: 'CALLED_DECISION_ERROR',
						elementId: 'child-decide',
						elementInstanceKey: '7002',
					}),
				]),
			}),
			mockQueryDecisionInstancesEndpoint({
				schema: z.object({
					filter: z.object({elementInstanceKey: z.object({$in: z.tuple([z.literal('7001'), z.literal('7002')])})}),
				}),
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [
							createDecisionInstance({
								elementInstanceKey: '7001',
								decisionEvaluationInstanceKey: '123567',
								state: 'FAILED',
								evaluationDate: '2022-01-20T14:00:00.000Z',
							}),
							createDecisionInstance({
								elementInstanceKey: '7001',
								decisionEvaluationInstanceKey: '123560',
								state: 'FAILED',
								evaluationDate: '2022-01-20T13:00:00.000Z',
							}),
							createDecisionInstance({
								elementInstanceKey: '7001',
								decisionEvaluationInstanceKey: '123568',
								decisionDefinitionName: 'Required Decision',
								evaluationDate: '2022-01-20T14:00:00.000Z',
							}),
							createDecisionInstance({
								elementInstanceKey: '7002',
								processInstanceKey: '9001',
								decisionEvaluationInstanceKey: '123570',
								decisionDefinitionName: 'Child Decision',
								state: 'FAILED',
							}),
						],
					}),
				),
				failureResponse: serverError(),
			}),
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({processInstanceKey: z.object({$in: z.tuple([z.literal('9001')])})}),
				}),
				failureResponse: serverError(),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '9001', processDefinitionName: 'Child Process'})],
					}),
				),
			}),
		);
		const screen = await renderIncidents('?tenantId=tenant-a');

		await expect
			.element(screen.getByRole('link', {name: 'Invoice Classification - 123567'}))
			.toHaveAttribute('href', '/operate/decisions/123567?tenantId=tenant-a');
		await expect
			.element(screen.getByRole('link', {name: 'child-task - Child Process - 9001'}))
			.toHaveAttribute('href', '/operate/processes/9001?elementId=child-task&tenantId=tenant-a');
		await expect
			.element(screen.getByRole('link', {name: 'Child Decision - 123570'}))
			.toHaveAttribute('href', '/operate/decisions/123570?tenantId=tenant-a');
		await expect.element(screen.getByRole('button', {name: 'Retry Incident'})).toHaveLength(1);
	});

	it('should point to the called instance when the selected call activity has no own incidents', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({
						elementId: 'call',
						elementInstanceKey: ELEMENT_INSTANCE_KEY,
						type: 'CALL_ACTIVITY',
						hasIncident: true,
					}),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: incidentsResponse([])}),
			mockQueryProcessInstancesEndpoint({
				schema: z.object({
					filter: z.object({parentElementInstanceKey: z.literal(ELEMENT_INSTANCE_KEY), hasIncident: z.literal(true)}),
				}),
				successResponse: HttpResponse.json(
					createQueryProcessInstancesResponse({
						items: [createProcessInstance({processInstanceKey: '9001', processDefinitionName: 'Child Process'})],
					}),
				),
				failureResponse: serverError(),
			}),
		);
		const screen = await renderIncidents(
			`?elementId=call&elementInstanceKey=${ELEMENT_INSTANCE_KEY}&tenantId=tenant-a`,
		);

		await expect.element(screen.getByText('No incidents on this element')).toBeVisible();
		await expect
			.element(screen.getByRole('link', {name: 'View in Child Process'}))
			.toHaveAttribute('href', '/operate/processes/9001?tenantId=tenant-a');
	});

	it('should show the job and full error message of an expanded incident without selecting it', async ({worker}) => {
		const errorMessage = 'Expression failed\nat line 3';
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident({errorMessage})])}),
		);
		const screen = await renderIncidents();

		await userEvent.click(incidentRow(screen, 'Expression failed').getByRole('button', {name: 'Expand row'}));

		await expect.element(screen.getByText('2251799813685291')).toBeVisible();
		await expect.element(screen.getByRole('definition').filter({hasText: 'at line 3'})).toBeVisible();
		await expect.element(incidentRow(screen, 'Expression failed').getByText('Selected')).not.toBeInTheDocument();
	});

	it('should offer the full error message viewer only for long or multiline error messages', async ({worker}) => {
		const longSingleLineErrorMessage = 'A'.repeat(201);
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: incidentsResponse([
					createIncident({incidentKey: '1', errorMessage: 'Multiline failure\nat line 3'}),
					createIncident({incidentKey: '2', errorMessage: longSingleLineErrorMessage}),
					createIncident({incidentKey: '3', errorMessage: 'Short failure'}),
				]),
			}),
		);
		const screen = await renderIncidents();

		await userEvent.click(incidentRow(screen, 'Multiline failure').getByRole('button', {name: 'Expand row'}));
		await userEvent.click(incidentRow(screen, longSingleLineErrorMessage).getByRole('button', {name: 'Expand row'}));
		await userEvent.click(incidentRow(screen, 'Short failure').getByRole('button', {name: 'Expand row'}));

		await expect.element(incidentRow(screen, 'Multiline failure').getByRole('button', {name: 'More'})).toBeVisible();
		await expect
			.element(incidentRow(screen, longSingleLineErrorMessage).getByRole('button', {name: 'More'}))
			.toBeVisible();
		await expect
			.element(incidentRow(screen, 'Short failure').getByRole('button', {name: 'More'}))
			.not.toBeInTheDocument();
	});

	it('should show the full error message in a dialog', async ({worker}) => {
		const errorMessage = 'Expression failed\nat line 3';
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident({errorMessage})])}),
		);
		const screen = await renderIncidents();
		await userEvent.click(incidentRow(screen, 'Expression failed').getByRole('button', {name: 'Expand row'}));

		await userEvent.click(screen.getByRole('button', {name: 'More'}));

		const dialog = screen.getByRole('dialog', {name: 'Element "Review invoice" Error'});
		await expect.element(dialog).toBeVisible();
		await expect.element(dialog.getByRole('textbox', {name: 'Value'})).toBeVisible();
		await expect.element(dialog.getByRole('button', {name: 'Copy', exact: true})).toBeVisible();
	});

	it('should show None as the job of an expanded incident without a job', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				successResponse: incidentsResponse([createIncident({jobKey: null, errorMessage: 'Expression failed'})]),
			}),
		);
		const screen = await renderIncidents();

		await userEvent.click(incidentRow(screen, 'Expression failed').getByRole('button', {name: 'Expand row'}));

		await expect.element(screen.getByText('None')).toBeVisible();
	});

	it('should sort the incidents by the clicked column', async ({worker}) => {
		const newer = createIncident({incidentKey: '1', errorMessage: 'Newer incident'});
		const older = createIncident({incidentKey: '2', errorMessage: 'Older incident'});
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({
				schema: z.object({sort: z.tuple([z.object({field: z.literal('errorType'), order: z.literal('DESC')})])}),
				successResponse: incidentsResponse([older, newer]),
				failureResponse: incidentsResponse([newer, older]),
			}),
		);
		const screen = await renderIncidents();
		await expect.element(incidentRow(screen, 'Newer incident')).toBeVisible();
		await expect.element(screen.getByRole('row').nth(1)).toMatchTextContent('Newer incident');
		await expect.element(screen.getByRole('row').nth(2)).toMatchTextContent('Older incident');

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Type'}));

		await expect.element(screen.getByRole('row').nth(1)).toMatchTextContent('Older incident');
		await expect.element(screen.getByRole('row').nth(2)).toMatchTextContent('Newer incident');
	});

	it('should point to the failed decision when the selected business rule task has no own incidents', async ({
		worker,
	}) => {
		worker.use(...enrichment());
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({
						elementId: 'decide',
						elementInstanceKey: ELEMENT_INSTANCE_KEY,
						type: 'BUSINESS_RULE_TASK',
						hasIncident: true,
					}),
				),
			}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: incidentsResponse([])}),
			mockQueryDecisionInstancesEndpoint({
				schema: z.object({filter: z.object({elementInstanceKey: z.literal(ELEMENT_INSTANCE_KEY)})}),
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [
							createDecisionInstance({decisionEvaluationInstanceKey: '123568', decisionDefinitionName: 'Required'}),
							createDecisionInstance({
								decisionEvaluationInstanceKey: '123567',
								decisionDefinitionName: 'Failing Decision',
								state: 'FAILED',
							}),
							createDecisionInstance({decisionEvaluationInstanceKey: '123569', decisionDefinitionName: 'Other'}),
						],
					}),
				),
				failureResponse: serverError(),
			}),
		);
		const screen = await renderIncidents(`?elementId=decide&elementInstanceKey=${ELEMENT_INSTANCE_KEY}`);

		await expect
			.element(screen.getByRole('link', {name: 'View in Failing Decision'}))
			.toHaveAttribute('href', '/operate/decisions/123567');
	});

	it('should retry an incident by restoring its job retries and resolving it', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()]), once: true}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([])}),
			mockUpdateJobEndpoint({
				schema: z.object({changeset: z.object({retries: z.literal(1)})}),
				successResponse: new HttpResponse(null, {status: 204}),
				failureResponse: serverError(),
			}),
			mockResolveIncidentEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetIncidentEndpoint({successResponse: HttpResponse.json(createIncident({state: 'RESOLVED'}))}),
		);
		const screen = await renderIncidents();

		await userEvent.click(screen.getByRole('button', {name: 'Retry Incident'}));

		await expect.element(screen.getByText('No open incidents')).toBeVisible();
	});

	it('should report a retry whose incident cannot be read back', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident({jobKey: null})])}),
			mockResolveIncidentEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetIncidentEndpoint({
				successResponse: HttpResponse.json(createProblemDetails({status: 403}), {status: 403}),
			}),
		);
		const screen = await renderIncidents();

		await userEvent.click(screen.getByRole('button', {name: 'Retry Incident'}));

		await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Retry Incident'})).toBeEnabled();
	});

	it('should keep a pending retry disabled until the incident is resolved', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident({jobKey: null})])}),
			mockResolveIncidentEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetIncidentEndpoint({
				successResponse: HttpResponse.json(createIncident({state: 'ACTIVE'})),
				delay: 'infinite',
			}),
		);
		const screen = await renderIncidents();

		await userEvent.click(screen.getByRole('button', {name: 'Retry Incident'}));

		await expect.element(screen.getByRole('button', {name: 'Retry Incident'})).toBeDisabled();
		await expect.element(screen.getByRole('status').getByText('Retrying...')).toBeVisible();
	});

	it('should not select the incident element when retrying the incident', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident({jobKey: null})])}),
			mockResolveIncidentEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockGetIncidentEndpoint({
				successResponse: HttpResponse.json(createIncident({state: 'ACTIVE'})),
				delay: 'infinite',
			}),
		);
		const screen = await renderIncidents();

		await userEvent.click(screen.getByRole('button', {name: 'Retry Incident'}));

		await expect.element(screen.getByRole('status').getByText('Retrying...')).toBeVisible();
		await expect.element(incidentRow(screen, 'No more retries left.').getByText('Selected')).not.toBeInTheDocument();
	});

	it('should disable retrying while the process instance is suspended', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}));
		const screen = await renderIncidents('', {state: 'SUSPENDED'});

		await expect.element(screen.getByRole('button', {name: 'Retry Incident'})).toBeDisabled();
	});

	it('should select a multi-instance body incident as the body', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({
						elementId: 'task-1',
						elementInstanceKey: ELEMENT_INSTANCE_KEY,
						type: 'MULTI_INSTANCE_BODY',
						hasIncident: true,
					}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}),
		);
		const screen = await renderIncidents();

		await userEvent.click(
			incidentRow(screen, 'No more retries left.').getByRole('cell', {name: 'Job: No retries left.'}),
		);

		await expect.element(incidentRow(screen, 'No more retries left.').getByText('Selected')).toBeInTheDocument();
	});

	it('should show the empty state on a first visit to a process instance without incidents', async ({worker}) => {
		worker.use(...enrichment());
		const screen = await renderIncidents('', {hasIncident: false});

		await expect.element(screen.getByText('No open incidents')).toBeVisible();
	});

	it('should not render an empty result heading when there are no incidents', async ({worker}) => {
		worker.use(...enrichment());
		const screen = await renderIncidents('', {hasIncident: false});

		await expect.element(screen.getByText('No open incidents')).toBeVisible();
		await expect.element(screen.getByRole('heading', {level: 2})).not.toBeInTheDocument();
	});

	it('should keep the operations column pinned to the right edge of the table', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}));
		const screen = await renderIncidents();

		await expect.element(incidentRow(screen, 'No more retries left.')).toBeVisible();
		const header = screen.getByRole('cell', {name: 'Operations', exact: true}).first().element();
		expect(getComputedStyle(header).position).toBe('sticky');
		expect(getComputedStyle(header).right).toBe('0px');
	});

	it('should show an error message when the incidents cannot be fetched', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(mockQueryProcessInstanceIncidentsEndpoint({successResponse: serverError()}));
		const screen = await renderIncidents();

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should select the incident element on row click and clear it on a second click', async ({worker}) => {
		worker.use(...enrichment());
		worker.use(
			mockGetElementInstanceEndpoint({
				successResponse: HttpResponse.json(
					createElementInstance({elementId: 'task-1', elementInstanceKey: ELEMENT_INSTANCE_KEY, hasIncident: true}),
				),
			}),
			mockQueryProcessInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}),
			mockQueryElementInstanceIncidentsEndpoint({successResponse: incidentsResponse([createIncident()])}),
		);
		const screen = await renderIncidents();

		await userEvent.click(incidentRow(screen, 'No more retries left.'));

		await expect.element(incidentRow(screen, 'No more retries left.').getByText('Selected')).toBeInTheDocument();

		await userEvent.click(incidentRow(screen, 'No more retries left.'));

		await expect.element(incidentRow(screen, 'No more retries left.').getByText('Selected')).not.toBeInTheDocument();
	});
});
