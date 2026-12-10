/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect} from 'vitest';
import {userEvent} from 'vitest/browser';
import {http, HttpResponse} from 'msw';
import {z} from 'zod';
import {
	endpoints,
	queryDecisionInstancesRequestBodySchema,
	type QueryDecisionInstancesRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockGetDecisionDefinitionXmlEndpoint,
	mockQueryDecisionDefinitionsEndpoint,
	mockQueryDecisionInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createDecisionDefinition,
	createQueryDecisionDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/decision-definitions';
import {DMN_XML} from '#/shared-test-modules/api-mocks/decision-definition-xmls';
import {
	createDecisionInstance,
	createQueryDecisionInstancesResponse,
} from '#/shared-test-modules/api-mocks/decision-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {DecisionsHarness} from './DecisionsHarness';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {createLicense} from '#/shared-test-modules/api-mocks/license';
import {Header} from '#/shared/header/components/Header';
import {PageContent} from '#/shared/header/components/styled';
import {mockQueryDecisionDefinitionsEndpointByFilter} from './mockQueryDecisionDefinitionsEndpointByFilter';

const DECISION_DEFINITIONS = HttpResponse.json(
	createQueryDecisionDefinitionsResponse({
		items: [
			createDecisionDefinition({name: 'Invoice Approval', decisionDefinitionId: 'invoice-approval', version: 2}),
			createDecisionDefinition({name: 'Invoice Approval', decisionDefinitionId: 'invoice-approval', version: 1}),
			createDecisionDefinition({name: 'Discount Rate', decisionDefinitionId: 'discount-rate', version: 1}),
		],
	}),
);

const EMPTY_DECISION_INSTANCES = HttpResponse.json(createQueryDecisionInstancesResponse());

function DecisionsWithHeader() {
	return (
		<>
			<Header currentUser={createCurrentUser()} license={createLicense()} />
			<PageContent>
				<DecisionsHarness />
			</PageContent>
		</>
	);
}

function renderDecisionsPage(searchParams: Record<string, string> = {}, legacy = false) {
	const query = new URLSearchParams({
		...(legacy ? {} : {evaluated: 'true', failed: 'true'}),
		...searchParams,
	}).toString();
	return renderWithRouter(DecisionsHarness, {
		path: '/operate-carbon/decisions',
		initialEntry: `/operate-carbon/decisions?${query}`,
	});
}

describe('<Decisions />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should render the filter sections', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage();

		await expect.element(screen.getByText('Instances States')).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toBeVisible();
		await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).toBeVisible();
		await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).toBeVisible();
	});

	it('should disable the version dropdown until a decision is selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage();

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toBeDisabled();
	});

	it('should enable the version dropdown once a decision is selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage({decisionDefinitionId: 'invoice-approval'});

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).not.toBeDisabled();
	});

	it('should preselect the latest version when a decision is selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({decisionDefinitionId: 'discount-rate', decisionDefinitionVersion: '1'});

		const nameCombobox = screen.getByRole('combobox', {name: 'Name'});
		await nameCombobox.click({force: true});
		await nameCombobox.fill('Invoice Approval');
		await userEvent.keyboard('{Enter}');

		const getSearch = () => screen.router.state.location.search as Record<string, unknown>;
		await expect
			.poll(getSearch)
			.toMatchObject({decisionDefinitionId: 'invoice-approval', decisionDefinitionVersion: 2});
	});

	it('should offer only the existing version for a single-version decision', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({decisionDefinitionId: 'discount-rate', decisionDefinitionVersion: '1'});

		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('1');
		await screen.getByRole('combobox', {name: 'Name'}).fill('Discount Rate');
		await userEvent.keyboard('{Tab}{ArrowDown}');

		await expect.element(screen.getByRole('option', {name: '1'})).toBeVisible();
		await expect.element(screen.getByRole('option', {name: 'All versions'})).not.toBeInTheDocument();
	});

	it('should list the latest decision versions of every page sorted by name', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({
				once: true,
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [createDecisionDefinition({name: 'Invoice Approval', decisionDefinitionId: 'invoice-approval'})],
						page: {totalItems: 1, hasMoreTotalItems: true, endCursor: 'second-page'},
					}),
				),
			}),
			mockQueryDecisionDefinitionsEndpoint({
				once: true,
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [createDecisionDefinition({name: 'Discount Rate', decisionDefinitionId: 'discount-rate'})],
						page: {totalItems: 1, hasMoreTotalItems: true, endCursor: 'third-page'},
					}),
				),
			}),
			mockQueryDecisionDefinitionsEndpoint({
				schema: z.object({
					filter: z.object({isLatestVersion: z.literal(true)}),
					page: z.object({after: z.literal('third-page'), limit: z.literal(1000)}),
				}),
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [createDecisionDefinition({name: 'Approval Matrix', decisionDefinitionId: 'approval-matrix'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage();
		await screen.getByRole('combobox', {name: 'Name'}).click({force: true});

		await expect.element(screen.getByRole('option').nth(0)).toHaveTextContent('Approval Matrix');
		await expect.element(screen.getByRole('option').nth(1)).toHaveTextContent('Discount Rate');
		await expect.element(screen.getByRole('option').nth(2)).toHaveTextContent('Invoice Approval');
	});

	it('should resolve a selected decision outside the loaded definitions page', async ({worker}) => {
		const selectedDefinition = createDecisionDefinition({
			name: 'Later Decision',
			decisionDefinitionId: 'later-decision',
			version: 2,
		});
		const olderDefinition = createDecisionDefinition({
			name: 'Later Decision',
			decisionDefinitionId: 'later-decision',
			version: 1,
		});
		worker.use(
			mockQueryDecisionDefinitionsEndpointByFilter({
				unfilteredResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [],
						page: {hasMoreTotalItems: true, totalItems: 1001},
					}),
				),
				filteredResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse({items: [selectedDefinition]})),
				versionsResponses: [
					HttpResponse.json(
						createQueryDecisionDefinitionsResponse({
							items: [selectedDefinition],
							page: {totalItems: 2, endCursor: 'next-page', hasMoreTotalItems: true},
						}),
					),
					HttpResponse.json(
						createQueryDecisionDefinitionsResponse({
							items: [olderDefinition],
							page: {totalItems: 2},
						}),
					),
				],
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({
			decisionDefinitionId: 'later-decision',
			decisionDefinitionVersion: '2',
		});

		await expect.element(screen.getByRole('heading', {name: 'Later Decision'})).toBeVisible();
		await expect.element(screen.getByRole('combobox', {name: 'Name'})).toHaveValue('Later Decision');
		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('2');
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));
		await expect.element(screen.getByRole('option', {name: '1'})).toBeVisible();
		expect((screen.router.state.location.search as Record<string, unknown>).decisionDefinitionId).toBe(
			'later-decision',
		);
	});

	it('should offer historical versions beyond 1000 when the reported total is accurate', async ({worker}) => {
		const definition = {
			name: 'Historical Approval',
			decisionDefinitionId: 'historical-approval',
		};
		const latestDefinition = createDecisionDefinition({...definition, version: 1001});
		const latestResponse = HttpResponse.json(createQueryDecisionDefinitionsResponse({items: [latestDefinition]}));
		worker.use(
			mockQueryDecisionDefinitionsEndpointByFilter({
				unfilteredResponse: latestResponse,
				filteredResponse: latestResponse,
				versionsResponses: [
					HttpResponse.json(
						createQueryDecisionDefinitionsResponse({
							items: Array.from({length: 1000}, (_, index) =>
								createDecisionDefinition({...definition, version: 1001 - index}),
							),
							page: {totalItems: 1001, hasMoreTotalItems: false, endCursor: 'historical-page-2'},
						}),
					),
					HttpResponse.json(
						createQueryDecisionDefinitionsResponse({
							items: [createDecisionDefinition({...definition, version: 1})],
							page: {totalItems: 1001, hasMoreTotalItems: false},
						}),
					),
				],
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({
			decisionDefinitionId: definition.decisionDefinitionId,
			decisionDefinitionVersion: '1001',
		});
		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('1001');
		await userEvent.click(screen.getByRole('combobox', {name: 'Version'}));

		await expect.element(screen.getByRole('option', {name: '1', exact: true})).toBeVisible();
	});

	it('should stop version pagination on an empty page even when it carries a cursor', async ({worker}) => {
		let versionRequests = 0;
		const selectedDefinition = createDecisionDefinition({
			name: 'Empty Version Page',
			decisionDefinitionId: 'empty-version-page',
			version: 1,
		});
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({
				schema: z
					.object({
						filter: z.object({
							decisionDefinitionId: z.literal(selectedDefinition.decisionDefinitionId),
							version: z.never().optional(),
						}),
					})
					.transform((body) => {
						versionRequests += 1;
						return body;
					}),
				successResponse: HttpResponse.json(
					createQueryDecisionDefinitionsResponse({
						items: [],
						page: {totalItems: 1, hasMoreTotalItems: true, endCursor: 'stale-cursor'},
					}),
				),
				failureResponse: HttpResponse.json(createQueryDecisionDefinitionsResponse({items: [selectedDefinition]})),
			}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
		);

		const screen = await renderDecisionsPage({
			decisionDefinitionId: selectedDefinition.decisionDefinitionId,
			decisionDefinitionVersion: '1',
		});
		await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('1');
		await expect.poll(() => screen.queryClient.isFetching()).toBe(0);

		expect(versionRequests).toBe(1);
	});

	it('should ask for a tenant when a decision version exists in multiple tenants', async ({worker}) => {
		const definitions = HttpResponse.json(
			createQueryDecisionDefinitionsResponse({
				items: [
					createDecisionDefinition({
						name: 'Invoice Approval',
						decisionDefinitionId: 'invoice-approval',
						version: 1,
						tenantId: '<tenant-A>',
					}),
					createDecisionDefinition({
						name: 'Invoice Approval',
						decisionDefinitionId: 'invoice-approval',
						version: 1,
						tenantId: '<tenant-B>',
					}),
				],
			}),
		);
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: definitions}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);

		const screen = await renderDecisionsPage({
			decisionDefinitionId: 'invoice-approval',
			decisionDefinitionVersion: '1',
			tenantId: 'all',
		});

		await expect.element(screen.getByText('Decision "Invoice Approval" exists in more than one Tenant')).toBeVisible();
	});

	it('should send the evaluation date range as ISO-8601 in the instances request', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({
				schema: z.looseObject({
					filter: z.looseObject({
						evaluationDate: z.strictObject({
							$gt: z.literal('2024-01-01T08:00:00.000Z'),
							$lt: z.literal('2024-01-02T08:00:00.000Z'),
						}),
					}),
				}),
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [createDecisionInstance({decisionEvaluationInstanceKey: '123567'})],
					}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);

		const screen = await renderDecisionsPage({
			evaluationDateFrom: '2024-01-01T10:00:00.000+0200',
			evaluationDateTo: '2024-01-02T10:00:00.000+0200',
		});

		await expect.element(screen.getByTitle('View decision instance 123567')).toBeVisible();
	});

	it.for([
		{label: 'Name', field: 'decisionDefinitionName'},
		{label: 'Decision Instance Key', field: 'decisionEvaluationInstanceKey'},
		{label: 'Version', field: 'decisionDefinitionVersion'},
		{label: 'Process Instance Key', field: 'processInstanceKey'},
	] as const)('should sort the instances by $label from the column header', async ({label, field}, {worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({items: [createDecisionInstance({decisionEvaluationInstanceKey: '1'})]}),
				),
			}),
		);

		const screen = await renderDecisionsPage();
		await expect.element(screen.getByTitle('View decision instance 1')).toBeVisible();

		worker.use(
			mockQueryDecisionInstancesEndpoint({
				schema: z.looseObject({
					sort: z.tuple([z.strictObject({field: z.literal(field), order: z.literal('DESC')})]),
				}),
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({items: [createDecisionInstance({decisionEvaluationInstanceKey: '2'})]}),
				),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
		);
		await userEvent.click(screen.getByRole('columnheader', {name: `Sort by ${label}`}));

		await expect.element(screen.getByTitle('View decision instance 2')).toBeVisible();
	});

	describe('legacy bookmarks', () => {
		it('should apply a lowercase sort order from a legacy URL', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({
					schema: z.looseObject({
						sort: z.tuple([z.strictObject({field: z.literal('decisionDefinitionName'), order: z.literal('ASC')})]),
					}),
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '1'})],
						}),
					),
					failureResponse: new HttpResponse(null, {status: 400}),
				}),
			);

			const screen = await renderDecisionsPage({sort: 'decisionDefinitionName+asc'});

			await expect.element(screen.getByTitle('View decision instance 1')).toBeVisible();
		});

		it('should not query instances when a bookmarked filter has no selected states', async ({worker}) => {
			worker.use(mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}));

			const screen = await renderDecisionsPage({tenantId: '<default>'}, true);

			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).not.toBeChecked();
			await expect.element(screen.getByText('To see some results, select at least one Instance state')).toBeVisible();
		});

		it('should hide previous rows and deletion when returning to a no-state bookmark', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '123567'})],
						}),
					),
				}),
			);

			const screen = await renderDecisionsPage({}, true);
			await screen.router.navigate({
				to: '/operate-carbon/decisions',
				search: {evaluated: true, failed: true},
			});
			await expect.element(screen.getByRole('link', {name: 'View decision instance 123567'})).toBeVisible();
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 123567'}), {force: true});
			await expect.element(screen.getByRole('button', {name: 'Delete'})).toBeVisible();

			screen.router.history.back();
			await expect.element(screen.getByText('To see some results, select at least one Instance state')).toBeVisible();
			await expect.element(screen.getByRole('link', {name: 'View decision instance 123567'})).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Delete'})).not.toBeInTheDocument();
		});

		it('should accept explicit false in a bookmarked URL without broadening the API filter', async ({worker}) => {
			let requestedFilter: QueryDecisionInstancesRequestBody['filter'];
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				http.post(endpoints.queryDecisionInstances.getUrl(), async ({request}) => {
					const body = queryDecisionInstancesRequestBodySchema.parse(await request.json());
					requestedFilter = body.filter;
					return EMPTY_DECISION_INSTANCES.clone();
				}),
			);

			const screen = await renderDecisionsPage({evaluated: 'false', failed: 'true'}, true);

			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).toBeChecked();
			await expect.poll(() => requestedFilter).toMatchObject({state: {$in: ['FAILED']}});
		});

		it('should preserve tenant and all-version selection in the instances request', async ({worker}) => {
			let requestedFilter: QueryDecisionInstancesRequestBody['filter'];
			worker.use(
				mockQueryDecisionDefinitionsEndpointByFilter({
					unfilteredResponse: DECISION_DEFINITIONS,
					filteredResponse: DECISION_DEFINITIONS,
				}),
				http.post(endpoints.queryDecisionInstances.getUrl(), async ({request}) => {
					const body = queryDecisionInstancesRequestBodySchema.parse(await request.json());
					requestedFilter = body.filter;
					return EMPTY_DECISION_INSTANCES.clone();
				}),
				mockGetDecisionDefinitionXmlEndpoint({successResponse: HttpResponse.text(DMN_XML)}),
			);

			const screen = await renderDecisionsPage(
				{
					decisionDefinitionId: 'invoice-approval',
					decisionDefinitionVersion: 'all',
					tenantId: '<default>',
					evaluated: 'true',
				},
				true,
			);

			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).not.toBeChecked();
			await expect.element(screen.getByRole('combobox', {name: 'Version'})).toMatchTextContent('All versions');
			await expect
				.poll(() => requestedFilter)
				.toMatchObject({
					decisionDefinitionId: 'invoice-approval',
					tenantId: '<default>',
					state: {$in: ['EVALUATED']},
				});
			expect(requestedFilter?.decisionDefinitionVersion).toBeUndefined();
		});

		it('should preserve state selection through browser back and forward', async ({worker}) => {
			const requestedFilters: Array<QueryDecisionInstancesRequestBody['filter']> = [];
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				http.post(endpoints.queryDecisionInstances.getUrl(), async ({request}) => {
					const body = queryDecisionInstancesRequestBodySchema.parse(await request.json());
					requestedFilters.push(body.filter);
					return EMPTY_DECISION_INSTANCES.clone();
				}),
			);

			const screen = await renderDecisionsPage({evaluated: 'true'}, true);

			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).not.toBeChecked();
			await expect.poll(() => requestedFilters.at(-1)).toMatchObject({state: {$in: ['EVALUATED']}});

			await userEvent.click(screen.getByText('Failed'));
			await expect.poll(() => requestedFilters.at(-1)).toMatchObject({state: {$in: ['EVALUATED', 'FAILED']}});

			screen.router.history.back();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).toBeChecked();

			screen.router.history.forward();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).toBeChecked();
		});
	});

	describe('instance state checkboxes', () => {
		it('defaults to both evaluated and failed checked', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			);

			const screen = await renderDecisionsPage();

			await expect.element(screen.getByRole('checkbox', {name: 'Evaluated'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Failed'})).toBeChecked();
		});

		it('updates the URL when a checkbox is unchecked', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			);

			const screen = await renderDecisionsPage();
			const getSearch = () => screen.router.state.location.search as Record<string, unknown>;

			// force: the checkbox's labelText is a Stack with an icon, which visually covers the
			// native input and fails real-browser click actionability (see Processes' own tests).
			await screen.getByRole('checkbox', {name: 'Failed'}).click({force: true});

			await expect.poll(() => getSearch().failed).toBe(false);
		});
	});

	describe('reset button', () => {
		it('is disabled at the default filter state', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			);

			const screen = await renderDecisionsPage();

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).toBeDisabled();
		});

		it('is enabled once a decision is selected', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			);

			const screen = await renderDecisionsPage({decisionDefinitionId: 'invoice-approval'});

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).not.toBeDisabled();
		});

		it('is enabled once a non-default instance state checkbox is set', async ({worker}) => {
			worker.use(
				mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
				mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
			);

			const screen = await renderDecisionsPage({failed: 'false'});

			await expect.element(screen.getByRole('button', {name: 'Reset filters'})).not.toBeDisabled();
		});
	});

	it('should hide the optional filters on every click on Decisions in the header', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);
		const screen = await renderWithRouter(DecisionsWithHeader, {
			path: '/operate-carbon/decisions',
			initialEntry: '/operate-carbon/decisions?evaluated=true&failed=true',
		});
		const decisionsHeaderLink = screen.getByRole('link', {name: 'Decisions'});

		await userEvent.click(screen.getByRole('button', {name: 'More Filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Decision Instance Key(s)'}));
		await expect.element(screen.getByLabelText('Decision Instance Key(s)', {exact: true})).toBeVisible();

		await userEvent.click(decisionsHeaderLink);

		await expect.element(screen.getByRole('button', {name: 'More Filters'})).toBeVisible();
		await expect.element(screen.getByLabelText('Decision Instance Key(s)', {exact: true})).not.toBeInTheDocument();

		await userEvent.click(screen.getByRole('button', {name: 'More Filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Business ID'}));
		await expect.element(screen.getByLabelText('Business ID', {exact: true})).toBeVisible();

		await userEvent.click(decisionsHeaderLink);

		await expect.element(screen.getByRole('button', {name: 'More Filters'})).toBeVisible();
		await expect.element(screen.getByLabelText('Business ID', {exact: true})).not.toBeInTheDocument();
	});

	it('should validate Decision Instance Key(s) like legacy and filter by a key with an index', async ({worker}) => {
		worker.use(
			mockQueryDecisionDefinitionsEndpoint({successResponse: DECISION_DEFINITIONS}),
			mockQueryDecisionInstancesEndpoint({successResponse: EMPTY_DECISION_INSTANCES}),
		);
		const error = 'Key has to be a 16 to 20 digit number with an index, e.g. 2251799813702856-1';
		const screen = await renderDecisionsPage();
		const keyField = screen.getByLabelText('Decision Instance Key(s)', {exact: true});

		await userEvent.click(screen.getByRole('button', {name: 'More Filters'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Decision Instance Key(s)'}));
		await userEvent.fill(keyField, '2251799813702856');

		await expect.element(screen.getByText(error)).toBeVisible();

		worker.use(
			mockQueryDecisionInstancesEndpoint({
				schema: z.looseObject({
					filter: z.looseObject({
						decisionEvaluationInstanceKey: z.object({$in: z.tuple([z.literal('2251799813702856-1')])}).strict(),
					}),
				}),
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [createDecisionInstance({decisionEvaluationInstanceKey: '2251799813702856-1'})],
					}),
				),
				failureResponse: EMPTY_DECISION_INSTANCES,
			}),
		);
		await userEvent.fill(keyField, '2251799813702856-1');

		await expect.element(screen.getByRole('link', {name: 'View decision instance 2251799813702856-1'})).toBeVisible();
		await expect.element(screen.getByText(error)).not.toBeInTheDocument();
	});
});
