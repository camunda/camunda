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
import {HttpResponse} from 'msw';
import {z} from 'zod';
import {userEvent} from 'vitest/browser';
import {createInstance} from 'i18next';
import {I18nextProvider} from 'react-i18next';
import {translationResources} from '#/shared/i18n';
import {
	mockGetProcessDefinitionInstanceStatisticsEndpoint,
	mockGetProcessDefinitionInstanceVersionStatisticsEndpoint,
	mockQueryProcessDefinitionsEndpoint,
	mockCurrentUserEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createCurrentUser} from '#/shared-test-modules/api-mocks/current-user';
import {
	createProcessDefinitionInstanceStatistics,
	createProcessDefinitionInstanceVersionStatistics,
} from '#/shared-test-modules/api-mocks/process-definition-statistics';
import {createPaginatedResponse} from '#/shared-test-modules/api-mocks/shared';
import {
	createProcessDefinition,
	createQueryProcessDefinitionsResponse,
} from '#/shared-test-modules/api-mocks/process-definitions';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {InstancesByProcess} from './InstancesByProcess';

const REQUEST_SCHEMA = z.object({
	sort: z.array(
		z.object({
			field: z.enum(['activeInstancesWithIncidentCount', 'activeInstancesWithoutIncidentCount']),
			order: z.literal('DESC'),
		}),
	),
	page: z.object({from: z.number(), limit: z.literal(50)}),
});
const FAILURE_RESPONSE = new HttpResponse(null, {status: 400});
const ERROR_RESPONSE = new HttpResponse(null, {status: 500});
const NO_DRAINING_RESPONSE = HttpResponse.json(createQueryProcessDefinitionsResponse());
const ALPHA_PROCESS_LINK_NAME = '1 instance with incidents Alpha Process – 6 instances in 1 version 5 active instances';
const BETA_PROCESS_LINK_NAME = '0 instances with incidents Beta Process – 3 instances in 1 version 3 active instances';
const GAMMA_PROCESS_LINK_NAME = '1 instance with incidents Gamma Process – 3 instances in 1 version 2 active instances';

const PAGE_1_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p1',
				latestProcessDefinitionName: 'Alpha Process',
				activeInstancesWithoutIncidentCount: 5,
				activeInstancesWithIncidentCount: 1,
			}),
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p2',
				latestProcessDefinitionName: 'Beta Process',
				activeInstancesWithoutIncidentCount: 3,
			}),
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p3',
				latestProcessDefinitionName: 'Gamma Process',
				activeInstancesWithoutIncidentCount: 2,
				activeInstancesWithIncidentCount: 1,
			}),
		],
		page: {totalItems: 60, startCursor: null, endCursor: null, hasMoreTotalItems: true},
	}),
);

const PAGE_2_RESPONSE = HttpResponse.json(
	createPaginatedResponse({
		items: [
			createProcessDefinitionInstanceStatistics({
				processDefinitionId: 'p51',
				latestProcessDefinitionName: 'Page Two Process',
				activeInstancesWithoutIncidentCount: 1,
			}),
		],
		page: {totalItems: 60, startCursor: null, endCursor: null, hasMoreTotalItems: false},
	}),
);

describe('<InstancesByProcess />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
	});

	it('should render the list of instances by process', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		await expect.element(screen.getByRole('link', {name: ALPHA_PROCESS_LINK_NAME})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: BETA_PROCESS_LINK_NAME})).toBeVisible();
		await expect.element(screen.getByRole('link', {name: GAMMA_PROCESS_LINK_NAME})).toBeVisible();
	});

	it('should fetch the next page when scrolled to the bottom', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(
			() => (
				<div style={{height: '100px', display: 'flex', flexDirection: 'column'}}>
					<InstancesByProcess />
				</div>
			),
			{path: '/operate-carbon'},
		);

		await expect.element(screen.getByRole('link', {name: ALPHA_PROCESS_LINK_NAME})).toBeVisible();

		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_2_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
		);

		await userEvent.wheel(screen.getByTestId('instances-by-process-list'), {delta: {y: 10000}});

		await expect
			.element(
				screen.getByRole('link', {
					name: '0 instances with incidents Page Two Process – 1 instance in 1 version 1 active instance',
				}),
			)
			.toBeVisible();
	});

	it('should link each row to the processes page filtered by process', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'p1',
								latestProcessDefinitionName: 'Alpha Process',
								activeInstancesWithoutIncidentCount: 5,
								activeInstancesWithIncidentCount: 1,
							}),
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'p2',
								latestProcessDefinitionName: 'Beta Process',
								activeInstancesWithoutIncidentCount: 0,
								activeInstancesWithIncidentCount: 0,
							}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		const alphaProcessLink = screen.getByRole('link', {name: ALPHA_PROCESS_LINK_NAME});
		const betaProcessLink = screen.getByRole('link', {
			name: '0 instances with incidents Beta Process – 0 instances in 1 version 0 active instances',
		});

		await expect.element(alphaProcessLink).toBeVisible();
		await expect
			.element(alphaProcessLink)
			.toHaveAttribute(
				'href',
				'/operate-carbon/processes?process=p1&active=true&incidents=true&completed=false&canceled=false&suspended=false',
			);
		await expect
			.element(betaProcessLink)
			.toHaveAttribute(
				'href',
				'/operate-carbon/processes?process=p2&active=true&incidents=true&completed=true&canceled=true&suspended=false',
			);
	});

	it('should preserve the tenant of identical process IDs and the default tenant in drill-down links', async ({
		worker,
	}) => {
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {
						isMultiTenancyEnabled: true,
						isTenantsApiEnabled: true,
						isWaitStatesEnabled: true,
						maxRequestSize: 0,
					},
				}),
			),
		);
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'orders',
								tenantId: '<tenant-A>',
								latestProcessDefinitionName: 'Orders',
							}),
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'orders',
								tenantId: '<tenant-B>',
								latestProcessDefinitionName: 'Orders',
							}),
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'orders',
								tenantId: '<default>',
								latestProcessDefinitionName: 'Default Orders',
							}),
						],
						page: {totalItems: 3, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockCurrentUserEndpoint({
				successResponse: HttpResponse.json(
					createCurrentUser({
						tenants: [
							{tenantId: '<tenant-A>', name: 'Tenant A', description: null},
							{tenantId: '<tenant-B>', name: 'Tenant B', description: null},
							{tenantId: '<default>', name: 'Default Tenant', description: null},
						],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		for (const [name, tenant] of [
			['Tenant A', '<tenant-A>'],
			['Tenant B', '<tenant-B>'],
			['Default Tenant', '<default>'],
		] as const) {
			await expect
				.element(screen.getByRole('link', {name: new RegExp(name)}))
				.toHaveAttribute('href', expect.stringContaining(`process=orders&tenantId=${encodeURIComponent(tenant)}`));
		}
	});

	it.for([
		{
			language: 'en',
			oneVersion: 'Invoices – 1 instance in 1 version – Tenant A',
			multipleVersions: 'Orders – 2 instances in 2+ versions – Tenant A',
			version: 'Orders – 2 instances in version 2 – Tenant A',
		},
		{
			language: 'de',
			oneVersion: 'Invoices (Tenant A) – 1 Instanz in 1 Version',
			multipleVersions: 'Orders (Tenant A) – 2 Instanzen in 2+ Versionen',
			version: 'Orders (Tenant A) – 2 Instanzen in Version 2',
		},
		{
			language: 'fr',
			oneVersion: 'Invoices – 1 instance dans 1 version (Tenant A)',
			multipleVersions: 'Orders – 2 instances dans 2+ versions (Tenant A)',
			version: 'Orders – 2 instances dans la version 2 (Tenant A)',
		},
		{
			language: 'es',
			oneVersion: 'Invoices – 1 instancia en 1 versión – Tenant A',
			multipleVersions: 'Orders – 2 instancias en 2+ versiones – Tenant A',
			version: 'Orders – 2 instancias en la versión 2 – Tenant A',
		},
	] as const)(
		'should localize tenant-scoped process and version labels in $language without requiring the tenants API',
		async ({language, oneVersion, multipleVersions, version}, {worker}) => {
			const translations = createInstance();
			await translations.init({lng: language, resources: translationResources, interpolation: {escapeValue: false}});
			sessionStorage.setItem(
				'clientConfig',
				JSON.stringify(
					createSystemConfiguration({
						deployment: {
							isMultiTenancyEnabled: true,
							isTenantsApiEnabled: false,
							isWaitStatesEnabled: true,
							maxRequestSize: 0,
						},
					}),
				),
			);
			worker.use(
				mockGetProcessDefinitionInstanceStatisticsEndpoint({
					successResponse: HttpResponse.json(
						createPaginatedResponse({
							items: [
								createProcessDefinitionInstanceStatistics({
									processDefinitionId: 'orders',
									tenantId: '<tenant-A>',
									latestProcessDefinitionName: 'Orders',
									hasMultipleVersions: true,
									activeInstancesWithoutIncidentCount: 2,
								}),
								createProcessDefinitionInstanceStatistics({
									processDefinitionId: 'invoices',
									tenantId: '<tenant-A>',
									latestProcessDefinitionName: 'Invoices',
									activeInstancesWithoutIncidentCount: 1,
								}),
							],
							page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
						}),
					),
				}),
				mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({
					successResponse: HttpResponse.json(
						createPaginatedResponse({
							items: [
								createProcessDefinitionInstanceVersionStatistics({
									processDefinitionId: 'orders',
									processDefinitionName: 'Orders',
									processDefinitionVersion: 2,
									tenantId: '<tenant-A>',
									activeInstancesWithoutIncidentCount: 2,
								}),
							],
							page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
						}),
					),
				}),
				mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
				mockCurrentUserEndpoint({
					successResponse: HttpResponse.json(
						createCurrentUser({
							tenants: [{tenantId: '<tenant-A>', name: 'Tenant A', description: null}],
						}),
					),
				}),
			);

			const screen = await renderWithRouter(
				() => (
					<I18nextProvider i18n={translations}>
						<InstancesByProcess />
					</I18nextProvider>
				),
				{path: '/operate-carbon'},
			);

			await expect.element(screen.getByTitle(oneVersion)).toHaveAttribute('href', expect.stringContaining('tenantId='));
			await expect.element(screen.getByTitle(multipleVersions)).toBeVisible();
			await userEvent.click(screen.getByRole('button', {name: 'Expand current row'}));
			await expect
				.element(screen.getByTitle(version))
				.toHaveAttribute('href', expect.stringContaining('version=2&tenantId='));
		},
	);

	it('should preserve the tenant and version of expanded process links', async ({worker}) => {
		sessionStorage.setItem(
			'clientConfig',
			JSON.stringify(
				createSystemConfiguration({
					deployment: {
						isMultiTenancyEnabled: true,
						isTenantsApiEnabled: true,
						isWaitStatesEnabled: true,
						maxRequestSize: 0,
					},
				}),
			),
		);
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'orders',
								tenantId: '<tenant-B>',
								hasMultipleVersions: true,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'orders',
								tenantId: '<tenant-B>',
								processDefinitionVersion: 2,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
			mockCurrentUserEndpoint({successResponse: HttpResponse.json(createCurrentUser())}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});
		await expect.element(screen.getByRole('button', {name: 'Expand current row'})).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand current row'}));

		await expect
			.element(screen.getByRole('link', {name: /My Process.*version 2.*tenant-B/}))
			.toHaveAttribute('href', expect.stringContaining('process=orders&version=2&tenantId=%3Ctenant-B%3E'));
	});

	it('should request the expanded version rows ordered by incidents, then by active instances', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({processDefinitionId: 'orders', hasMultipleVersions: true}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({
				schema: z.looseObject({
					sort: z.tuple([
						z.strictObject({field: z.literal('activeInstancesWithIncidentCount'), order: z.literal('DESC')}),
						z.strictObject({field: z.literal('activeInstancesWithoutIncidentCount'), order: z.literal('DESC')}),
					]),
				}),
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'orders',
								processDefinitionVersion: 2,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});
		await userEvent.click(screen.getByRole('button', {name: 'Expand current row'}));

		await expect.element(screen.getByRole('link', {name: /My Process.*version 2/})).toBeVisible();
	});

	it('should show an error state when the request fails', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				successResponse: ERROR_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({successResponse: NO_DRAINING_RESPONSE}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		await expect.element(screen.getByText("Couldn't fetch data")).toBeVisible();
	});

	it('should show a draining indicator for process definitions scheduled for deletion', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: PAGE_1_RESPONSE,
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [createProcessDefinition({processDefinitionId: 'p2', state: 'DRAINING'})],
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		const betaProcessLink = screen.getByTitle('Beta Process – 3 instances in 1 version');
		const alphaProcessLink = screen.getByTitle('Alpha Process – 6 instances in 1 version');

		await expect.element(betaProcessLink).toBeVisible();
		await expect.element(alphaProcessLink).toBeVisible();
		await expect.element(betaProcessLink.getByTestId('draining-indicator')).toBeVisible();
		await expect.element(alphaProcessLink.getByTestId('draining-indicator')).not.toBeInTheDocument();
	});

	it('should show a draining indicator for a specific draining version when expanded', async ({worker}) => {
		worker.use(
			mockGetProcessDefinitionInstanceStatisticsEndpoint({
				schema: REQUEST_SCHEMA,
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceStatistics({
								processDefinitionId: 'p1',
								latestProcessDefinitionName: 'Alpha Process',
								hasMultipleVersions: true,
								activeInstancesWithoutIncidentCount: 4,
							}),
						],
						page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
				failureResponse: FAILURE_RESPONSE,
			}),
			mockQueryProcessDefinitionsEndpoint({
				successResponse: HttpResponse.json(
					createQueryProcessDefinitionsResponse({
						items: [
							createProcessDefinition({processDefinitionId: 'p1', processDefinitionKey: 'v2', state: 'DRAINING'}),
						],
					}),
				),
			}),
			mockGetProcessDefinitionInstanceVersionStatisticsEndpoint({
				successResponse: HttpResponse.json(
					createPaginatedResponse({
						items: [
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'p1',
								processDefinitionKey: 'v2',
								processDefinitionVersion: 2,
								activeInstancesWithoutIncidentCount: 3,
							}),
							createProcessDefinitionInstanceVersionStatistics({
								processDefinitionId: 'p1',
								processDefinitionKey: 'v1',
								processDefinitionVersion: 1,
								activeInstancesWithoutIncidentCount: 1,
							}),
						],
						page: {totalItems: 2, startCursor: null, endCursor: null, hasMoreTotalItems: false},
					}),
				),
			}),
		);

		const screen = await renderWithRouter(() => <InstancesByProcess />, {path: '/operate-carbon'});

		await expect.element(screen.getByTitle('Alpha Process – 4 instances in 2+ versions')).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Expand current row'}));

		const version2Link = screen.getByTitle('My Process – 3 instances in version 2');
		const version1Link = screen.getByTitle('My Process – 1 instance in version 1');

		await expect.element(version2Link).toBeVisible();
		await expect.element(version1Link).toBeVisible();
		await expect.element(version2Link.getByTestId('draining-indicator')).toBeVisible();
		await expect.element(version1Link.getByTestId('draining-indicator')).not.toBeInTheDocument();
	});
});
