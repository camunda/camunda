/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {afterEach, beforeEach, describe, expect, vi} from 'vitest';
import {userEvent} from 'vitest/browser';
import {HttpResponse} from 'msw';
import type {SetupWorker} from 'msw/browser';
import {it} from '#/vitest-modules/test-extend';
import {renderWithRouter} from '#/vitest-modules/render-with-router';
import {
	mockCreateDecisionInstancesDeletionBatchOperationEndpoint,
	mockQueryDecisionInstancesEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {
	createDecisionInstance,
	createQueryDecisionInstancesResponse,
} from '#/shared-test-modules/api-mocks/decision-instances';
import {createSystemConfiguration} from '#/shared-test-modules/api-mocks/system-configuration';
import {Notifications} from '#/shared/notifications/components/Notifications';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {InstancesTable} from './InstancesTable';
import {Toolbar} from './Toolbar';
import type {DecisionsSearch} from './decisionsFilter';

const BASE_SEARCH: DecisionsSearch = {evaluated: true, failed: true};
const DECISIONS_LIST_PATH = '/operate/decisions';

function renderInstancesTable({
	search = BASE_SEARCH,
	basepath = '',
}: {
	search?: DecisionsSearch;
	basepath?: string;
} = {}) {
	return renderWithRouter(
		() => (
			// The table's scroll container is `height: 100%` and needs a sized ancestor, which the
			// full page's Frame/ResizablePanel normally provides — give it one here in isolation.
			<div style={{height: '100vh'}}>
				<InstancesTable search={search} />
				<Notifications />
			</div>
		),
		{
			path: DECISIONS_LIST_PATH,
			basepath,
			initialEntry: `${basepath}${DECISIONS_LIST_PATH}`,
		},
	);
}

describe('<InstancesTable />', () => {
	beforeEach(() => {
		sessionStorage.setItem('clientConfig', JSON.stringify(createSystemConfiguration()));
	});

	afterEach(() => {
		sessionStorage.clear();
		notificationsStore.reset();
	});

	it('should render decision instance rows', async ({worker}) => {
		worker.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [
							createDecisionInstance({decisionEvaluationInstanceKey: '1', decisionDefinitionName: 'Invoice Approval'}),
							createDecisionInstance({decisionEvaluationInstanceKey: '2', decisionDefinitionName: 'Discount Rate'}),
						],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('Invoice Approval')).toBeVisible();
		await expect.element(screen.getByText('Discount Rate')).toBeVisible();
	});

	it('should show the business ID column only when at least one row has one', async ({worker}) => {
		worker.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [createDecisionInstance({decisionEvaluationInstanceKey: '1', businessId: 'order-1'})],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('order-1')).toBeVisible();
	});

	it('should render an empty message with no instance-state checkbox selected', async ({worker}) => {
		worker.use(
			mockQueryDecisionInstancesEndpoint({successResponse: HttpResponse.json(createQueryDecisionInstancesResponse())}),
		);

		const screen = await renderInstancesTable({search: {evaluated: false, failed: false}});

		await expect.element(screen.getByText('To see some results, select at least one Instance state')).toBeVisible();
	});

	it('should render an empty message when no instances match the filter', async ({worker}) => {
		worker.use(
			mockQueryDecisionInstancesEndpoint({successResponse: HttpResponse.json(createQueryDecisionInstancesResponse())}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('There are no Instances matching this filter set')).toBeVisible();
	});

	describe('selection and delete', () => {
		it('should show the toolbar once a row is selected, and hide it after discarding', async ({worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '1'})],
						}),
					),
				}),
			);

			const screen = await renderInstancesTable();

			await expect.element(screen.getByRole('button', {name: 'Delete'})).not.toBeInTheDocument();

			// force: Carbon's checkbox label visually covers the native input, failing real-browser actionability
			await screen.getByRole('checkbox', {name: 'Select row 1'}).click({force: true});

			await expect.element(screen.getByRole('button', {name: 'Delete'})).toBeVisible();
			await expect.element(screen.getByText('1 item selected')).toBeVisible();

			await screen.getByRole('button', {name: 'Discard'}).click();

			await expect.element(screen.getByRole('button', {name: 'Delete'})).not.toBeInTheDocument();
		});

		it('should mark a select-all count as truncated when more instances exist than counted', async ({worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [
								createDecisionInstance({decisionEvaluationInstanceKey: '1'}),
								createDecisionInstance({decisionEvaluationInstanceKey: '2'}),
							],
							page: {totalItems: 10000, hasMoreTotalItems: true},
						}),
					),
				}),
			);

			const screen = await renderInstancesTable();

			// force: Carbon's checkbox label visually covers the native input, failing real-browser actionability
			await screen.getByRole('checkbox', {name: 'Select row 1'}).click({force: true});
			await screen.getByRole('checkbox', {name: 'Select row 2'}).click({force: true});
			await expect.element(screen.getByText('2 items selected')).toBeVisible();

			await screen.getByRole('button', {name: 'Discard'}).click();

			await screen.getByRole('checkbox', {name: 'Select all rows'}).click({force: true});
			await expect.element(screen.getByText('10000+ items selected')).toBeVisible();

			await screen.getByRole('button', {name: 'Delete'}).click();
			await expect
				.element(screen.getByRole('dialog'))
				.toMatchTextContent('10000+ instances selected for delete operation.');
		});

		it('should select all again with one click after every row was deselected', async ({worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [
								createDecisionInstance({decisionEvaluationInstanceKey: '1'}),
								createDecisionInstance({decisionEvaluationInstanceKey: '2'}),
							],
						}),
					),
				}),
			);

			const screen = await renderInstancesTable();

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}), {force: true});
			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 1'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 2'})).toBeChecked();

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 1'}), {force: true});
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 2'}), {force: true});
			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 1'})).not.toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 2'})).not.toBeChecked();

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}), {force: true});

			await expect.element(screen.getByText('2 items selected')).toBeVisible();
			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 1'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row 2'})).toBeChecked();
		});

		describe('with a capped count that is only a lower bound', () => {
			async function renderWithEveryRowExcluded(worker: SetupWorker) {
				worker.use(
					mockQueryDecisionInstancesEndpoint({
						successResponse: HttpResponse.json(
							createQueryDecisionInstancesResponse({
								items: [
									createDecisionInstance({decisionEvaluationInstanceKey: '1'}),
									createDecisionInstance({decisionEvaluationInstanceKey: '2'}),
								],
								page: {totalItems: 2, hasMoreTotalItems: true},
							}),
						),
					}),
				);

				const screen = await renderInstancesTable();
				await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}), {force: true});
				await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 1'}), {force: true});
				await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 2'}), {force: true});
				await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).not.toBeChecked();
				return screen;
			}

			it('should keep the truncation marker when a row is re-included after every loaded row was excluded', async ({
				worker,
			}) => {
				const screen = await renderWithEveryRowExcluded(worker);

				await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 1'}), {force: true});

				await expect.element(screen.getByText('1+ items selected')).toBeVisible();
			});

			it('should select all with one header click after every loaded row was excluded', async ({worker}) => {
				const screen = await renderWithEveryRowExcluded(worker);

				await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}), {force: true});

				await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeChecked();
				await expect.element(screen.getByText('2+ items selected')).toBeVisible();
			});
		});

		it('should keep the truncation marker after exclusions reduce the counted selection to one', async () => {
			const screen = await renderWithRouter(
				() => (
					<Toolbar
						selectedCount={1}
						isCountTruncated
						includedIds={[]}
						excludedIds={Array.from({length: 9999}, (_, index) => `${index + 1}`)}
						filter={{}}
						onDeleted={vi.fn()}
						onDiscard={vi.fn()}
					/>
				),
				{path: DECISIONS_LIST_PATH},
			);

			await expect.element(screen.getByText('1+ items selected')).toBeVisible();
			await userEvent.click(screen.getByRole('button', {name: 'Delete'}));
			await expect
				.element(screen.getByRole('dialog'))
				.toMatchTextContent('1+ instances selected for delete operation.');
		});

		it('should start a deletion batch for the selected instance and clear the selection', async ({worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '1'})],
						}),
					),
				}),
				mockCreateDecisionInstancesDeletionBatchOperationEndpoint({
					successResponse: HttpResponse.json({
						batchOperationKey: 'batch-op-1',
						batchOperationType: 'DELETE_DECISION_INSTANCE',
					}),
				}),
			);

			const screen = await renderInstancesTable();

			// force: Carbon's checkbox label visually covers the native input, failing real-browser actionability
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 1'}), {force: true});
			await expect.element(screen.getByText('1 item selected')).toBeVisible();
			await userEvent.click(screen.getByRole('button', {name: 'Delete'}));
			const dialog = screen.getByRole('dialog');
			await expect.element(dialog).toBeVisible();
			await userEvent.click(dialog.getByRole('button', {name: 'Delete'}));

			await expect
				.element(
					screen
						.getByRole('alertdialog')
						.filter({hasText: 'The batch operation "Delete Decision Instance" has been started'}),
				)
				.toBeVisible();
			await expect.element(dialog).not.toBeInTheDocument();
			await expect.element(screen.getByText('1 item selected')).not.toBeInTheDocument();
			await expect.element(screen.getByRole('button', {name: 'Delete'})).not.toBeInTheDocument();
		});

		it('should show a permission warning when the delete request is forbidden', async ({worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '1'})],
						}),
					),
				}),
				mockCreateDecisionInstancesDeletionBatchOperationEndpoint({
					successResponse: new HttpResponse(null, {status: 403}),
				}),
			);

			const screen = await renderInstancesTable();

			// force: Carbon's checkbox label visually covers the native input, failing real-browser actionability
			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row 1'}), {force: true});
			await userEvent.click(screen.getByRole('button', {name: 'Delete'}));
			await userEvent.click(screen.getByRole('dialog').getByRole('button', {name: 'Delete'}));

			await expect.element(screen.getByText("You don't have permission to perform this operation")).toBeVisible();
		});
	});

	it.for([
		{basepath: '', expectedPathPrefix: ''},
		{basepath: '/camunda', expectedPathPrefix: '/camunda'},
	])(
		'should render process instance links with the correct basepath "$basepath"',
		async ({basepath, expectedPathPrefix}, {worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [
								createDecisionInstance({decisionEvaluationInstanceKey: '1', processInstanceKey: '2251799813685250'}),
							],
						}),
					),
				}),
			);

			const screen = await renderInstancesTable({basepath});

			await expect
				.element(screen.getByRole('link', {name: 'View process instance 2251799813685250'}))
				.toHaveAttribute('href', `${expectedPathPrefix}/operate/processes/2251799813685250`);
		},
	);

	it.for([
		{basepath: '', expectedPathPrefix: ''},
		{basepath: '/camunda', expectedPathPrefix: '/camunda'},
	])(
		'should render decision instance links with the correct basepath "$basepath"',
		async ({basepath, expectedPathPrefix}, {worker}) => {
			worker.use(
				mockQueryDecisionInstancesEndpoint({
					successResponse: HttpResponse.json(
						createQueryDecisionInstancesResponse({
							items: [createDecisionInstance({decisionEvaluationInstanceKey: '2251799813702856-1'})],
						}),
					),
				}),
			);

			const screen = await renderInstancesTable({basepath});

			await expect
				.element(screen.getByRole('link', {name: 'View decision instance 2251799813702856-1'}))
				.toHaveAttribute('href', `${expectedPathPrefix}/operate/decisions/2251799813702856-1`);
		},
	);

	it('should render "None" instead of a process instance link when the process instance key is missing', async ({
		worker,
	}) => {
		worker.use(
			mockQueryDecisionInstancesEndpoint({
				successResponse: HttpResponse.json(
					createQueryDecisionInstancesResponse({
						items: [createDecisionInstance({decisionEvaluationInstanceKey: '1', processInstanceKey: undefined})],
					}),
				),
			}),
		);

		const screen = await renderInstancesTable();

		await expect.element(screen.getByText('None')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: /view process instance/i})).not.toBeInTheDocument();
	});
});
