/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {cleanup, render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {toast} from '@camunda/design-system';
import {afterEach, describe, expect, vi} from 'vitest';
import {z} from 'zod';
import {createGroupRequestBodySchema, updateGroupRequestBodySchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {createAdminPageWrapper} from '#/vitest-modules/admin-page-wrapper';
import {
	mockCreateGroupEndpoint,
	mockDeleteGroupEndpoint,
	mockQueryGroupsEndpoint,
	mockUpdateGroupEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createGroup} from '#/shared-test-modules/api-mocks/groups';
import {AdminGroupsPage, type AdminGroupsPageProps} from './AdminGroupsPage';

async function renderPage(overrides: Partial<AdminGroupsPageProps> = {}) {
	const onSearchChange = vi.fn();
	const screen = await render(
		<AdminGroupsPage
			idPattern={null}
			groups={[createGroup()]}
			totalItems={1}
			search={{}}
			onSearchChange={onSearchChange}
			{...overrides}
		/>,
		{wrapper: createAdminPageWrapper()},
	);

	return {screen, onSearchChange};
}

describe('<AdminGroupsPage />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should offer to create the first group when there are no groups', async () => {
		const {screen} = await renderPage({groups: [], totalItems: 0});

		await expect.element(screen.getByText('No groups created yet')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'Learn more about groups'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));

		await expect.element(screen.getByRole('dialog')).toBeVisible();
	});

	it('should keep the table when a search finds no groups', async () => {
		const {screen} = await renderPage({groups: [], totalItems: 0, search: {search: 'nothing'}});

		await expect.element(screen.getByRole('searchbox')).toBeVisible();
		await expect.element(screen.getByText('No groups created yet')).not.toBeInTheDocument();
		await expect.element(screen.getByText('No groups found.')).toBeVisible();
	});

	it('should list groups', async () => {
		const {screen} = await renderPage({groups: [createGroup({groupId: 'ops', name: 'Operations'})]});

		await expect.element(screen.getByRole('cell', {name: 'ops'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Operations'})).toBeVisible();
	});

	it('should link each row to its group', async () => {
		const group = createGroup({groupId: 'ops/1'});
		const {screen} = await renderPage({groups: [group]});

		await expect.element(screen.getByRole('link', {name: 'ops/1'})).toHaveAttribute('href', '/admin/groups/ops%2F1');
	});

	it('should search by group ID once the reader stops typing', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});

		await userEvent.fill(screen.getByRole('searchbox'), 'ops');

		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'ops', page: undefined});
	});

	it('should keep what the reader typed while an earlier search is still loading', async () => {
		// given
		const props = {
			groups: [createGroup()],
			totalItems: 1,
			onSearchChange: vi.fn(),
		};
		const screen = await render(<AdminGroupsPage idPattern={null} {...props} search={{}} />, {
			wrapper: createAdminPageWrapper(),
		});
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.fill(screen.getByRole('searchbox'), 'ab');
		await vi.advanceTimersByTimeAsync(500);
		expect(props.onSearchChange).toHaveBeenCalledWith({search: 'ab', page: undefined});

		// when
		await userEvent.fill(screen.getByRole('searchbox'), 'abc');
		await screen.rerender(<AdminGroupsPage idPattern={null} {...props} search={{search: 'ab'}} />);

		// then
		await expect.element(screen.getByRole('searchbox')).toHaveValue('abc');
	});

	it('should reverse the group ID order when the reader sorts the column', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Group ID'}));

		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'groupId', sortOrder: 'desc', page: undefined});
	});

	it('should sort by name when the reader sorts that column', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Group name'}));

		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'name', sortOrder: 'asc', page: undefined});
	});

	it('should return to the first page when the page size changes', async () => {
		const {screen, onSearchChange} = await renderPage({search: {page: 3}, totalItems: 200});

		await userEvent.click(screen.getByRole('combobox'));
		await userEvent.click(screen.getByRole('option', {name: '50'}));

		expect(onSearchChange).toHaveBeenCalledWith({pageSize: 50, page: undefined});
	});

	it('should create a group', async ({worker}) => {
		const group = createGroup({groupId: 'ops', name: 'Operations'});
		worker.use(
			mockCreateGroupEndpoint({
				schema: createGroupRequestBodySchema.extend({groupId: z.literal('ops'), name: z.literal('Operations')}),
				successResponse: HttpResponse.json(group, {status: 201}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryGroupsEndpoint({successResponse: HttpResponse.json({items: [group], page: {totalItems: 1}})}),
		);
		const {screen} = await renderPage({groups: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'ops');
		await userEvent.fill(screen.getByLabelText('Group name'), 'Operations');
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		await expect.element(screen.getByText('Group Operations created')).toBeVisible();
	});

	it('should show an error on the group ID when it already exists', async ({worker}) => {
		worker.use(
			mockCreateGroupEndpoint({
				successResponse: HttpResponse.json(
					{type: 'about:blank', title: 'ALREADY_EXISTS', status: 409, detail: 'Group already exists'},
					{status: 409},
				),
			}),
		);
		const {screen} = await renderPage({groups: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'ops');
		await userEvent.fill(screen.getByLabelText('Group name'), 'Operations');
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		await expect.element(screen.getByText('A group with this ID already exists')).toBeVisible();
	});

	it("should show the backend's error detail when creating a group fails", async ({worker}) => {
		worker.use(
			mockCreateGroupEndpoint({
				successResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'UNAVAILABLE',
						status: 503,
						detail: 'Broker connection error',
						instance: '/v2/groups',
					},
					{status: 503},
				),
			}),
		);
		const {screen} = await renderPage({groups: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'ops');
		await userEvent.fill(screen.getByLabelText('Group name'), 'Operations');
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		await expect.element(screen.getByText('Failed to create group')).toBeVisible();
		await expect.element(screen.getByText('Broker connection error')).toBeVisible();
	});

	it('should require a group ID and name', async () => {
		const {screen} = await renderPage({groups: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		await expect.element(screen.getByText('Group ID is required')).toBeVisible();
		await expect.element(screen.getByText('Group name is required')).toBeVisible();
	});

	it('should reject an invalid group ID', async () => {
		const {screen} = await renderPage({groups: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'not valid!');
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		await expect.element(screen.getByText('Please enter a valid group ID')).toBeVisible();
	});

	it('should name the configured pattern when a group ID does not match it', async () => {
		// given
		const {screen} = await renderPage({groups: [], idPattern: '^[a-z]+$'});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'group1');
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		// then
		await expect
			.element(
				screen.getByText(
					'Must be at most 256 characters and match the ID pattern configured for this cluster: ^[a-z]+$',
				),
			)
			.toBeVisible();
	});

	it('should edit a group', async ({worker}) => {
		const group = createGroup({groupId: 'ops', name: 'Operations'});
		const updated = {...group, name: 'Ops team'};
		worker.use(
			mockUpdateGroupEndpoint({
				schema: updateGroupRequestBodySchema.extend({name: z.literal('Ops team')}),
				successResponse: HttpResponse.json(updated),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryGroupsEndpoint({successResponse: HttpResponse.json({items: [updated], page: {totalItems: 1}})}),
		);
		const {screen} = await renderPage({groups: [group]});

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Edit group'}));
		await userEvent.fill(screen.getByLabelText('Group name'), 'Ops team');
		await userEvent.click(screen.getByRole('button', {name: 'Edit group'}));

		await expect.element(screen.getByText('Group Ops team updated')).toBeVisible();
	});

	it('should delete a group', async ({worker}) => {
		const group = createGroup({groupId: 'ops'});
		worker.use(
			mockDeleteGroupEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockQueryGroupsEndpoint({successResponse: HttpResponse.json({items: [], page: {totalItems: 0}})}),
		);
		const {screen} = await renderPage({groups: [group]});

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete group'}));
		await userEvent.click(screen.getByRole('button', {name: 'Delete group'}).last());

		await expect.element(screen.getByText('Group ops deleted')).toBeVisible();
	});

	it('should warn when a created group cannot be confirmed on the server', async ({worker}) => {
		// given
		worker.use(
			mockCreateGroupEndpoint({successResponse: HttpResponse.json(createGroup({groupId: 'ops'}), {status: 201})}),
			mockQueryGroupsEndpoint({successResponse: HttpResponse.json({}, {status: 503})}),
		);
		const {screen} = await renderPage({groups: []});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}));
		await userEvent.fill(screen.getByLabelText('Group ID'), 'ops');
		await userEvent.fill(screen.getByLabelText('Group name'), 'Operations');
		vi.useFakeTimers();
		await userEvent.click(screen.getByRole('button', {name: 'Create group'}).last());

		// then
		await expect
			.poll(async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return screen.getByText("Couldn't confirm the change took effect");
			})
			.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toBeVisible();
	});

	it('should disable the delete confirmation while the deletion is pending', async ({worker}) => {
		worker.use(mockDeleteGroupEndpoint({successResponse: new HttpResponse(null, {status: 204}), delay: 'infinite'}));
		const {screen} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete group'}));
		const confirmButton = screen.getByRole('button', {name: 'Delete group'}).last();
		await userEvent.click(confirmButton);

		await expect.element(confirmButton).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: 'Cancel'})).toBeDisabled();
	});
});
