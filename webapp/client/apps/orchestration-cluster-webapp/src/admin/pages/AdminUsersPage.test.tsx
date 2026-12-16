/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import {z} from 'zod';
import {cleanup, render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {toast} from '@camunda/design-system';
import {afterEach, describe, expect, vi} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {createAdminPageWrapper} from '#/vitest-modules/admin-page-wrapper';
import {
	mockCreateUserEndpoint,
	mockDeleteUserEndpoint,
	mockQueryUsersEndpoint,
	mockUpdateUserEndpoint,
} from '#/shared-test-modules/mock-handlers';
import {createUser} from '#/shared-test-modules/api-mocks/users';
import {updateUserRequestBodySchema, type User} from '@camunda/camunda-api-zod-schemas/8.11';
import {AdminUsersPage, type AdminUsersPageProps} from './AdminUsersPage';

async function renderPage(overrides: Partial<AdminUsersPageProps> = {}) {
	const onSearchChange = vi.fn();
	const screen = await render(
		<AdminUsersPage
			users={[createUser()]}
			totalItems={1}
			idPattern={null}
			search={{}}
			onSearchChange={onSearchChange}
			{...overrides}
		/>,
		{wrapper: createAdminPageWrapper()},
	);

	return {screen, onSearchChange};
}

describe('<AdminUsersPage />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should offer to create the first user when there are no users', async () => {
		const {screen} = await renderPage({users: [], totalItems: 0});

		await expect.element(screen.getByText('No users created yet')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'Learn more about users'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));

		await expect.element(screen.getByRole('dialog')).toBeVisible();
	});

	it('should keep the table when a search finds no users', async () => {
		const {screen} = await renderPage({users: [], totalItems: 0, search: {search: 'nothing'}});

		await expect.element(screen.getByRole('searchbox')).toBeVisible();
		await expect.element(screen.getByText('No users created yet')).not.toBeInTheDocument();
	});

	it('should list users', async () => {
		const user: User = createUser({username: 'john.doe', name: 'John Doe', email: 'john.doe@example.com'});

		const {screen} = await renderPage({users: [user]});

		await expect.element(screen.getByRole('cell', {name: 'john.doe'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'John Doe'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'john.doe@example.com'})).toBeVisible();
	});

	it('should link each row to its user', async () => {
		const user = createUser({username: 'ops/1'});
		const {screen} = await renderPage({users: [user]});

		await expect.element(screen.getByRole('link', {name: 'ops/1'})).toHaveAttribute('href', '/admin/users/ops%2F1');
	});

	it('should search by username once the reader stops typing', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});

		await userEvent.fill(screen.getByRole('searchbox'), 'jane');

		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'jane', page: undefined});
	});

	it('should show the new URL search and not commit the stale draft when the URL search changes through navigation', async () => {
		// given
		const {screen} = await renderPage({search: {search: 'jane'}});
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		await userEvent.fill(screen.getByRole('searchbox'), 'john');

		// when
		const onSearchChange = vi.fn();
		await screen.rerender(
			<AdminUsersPage
				users={[createUser()]}
				totalItems={1}
				idPattern={null}
				search={{search: 'previous'}}
				onSearchChange={onSearchChange}
			/>,
		);

		// then
		await expect.element(screen.getByRole('searchbox')).toHaveValue('previous');
		await vi.advanceTimersByTimeAsync(1000);
		expect(onSearchChange).not.toHaveBeenCalled();
	});

	it('should show the new URL search when it changes through navigation and the reader has not edited the input', async () => {
		// given
		const {screen} = await renderPage({search: {search: 'jane'}});

		// when
		await screen.rerender(
			<AdminUsersPage
				users={[createUser()]}
				totalItems={1}
				idPattern={null}
				search={{search: 'previous'}}
				onSearchChange={vi.fn()}
			/>,
		);

		// then
		await expect.element(screen.getByRole('searchbox')).toHaveValue('previous');
	});

	it('should reverse the username order when the reader sorts the column', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Username'}));

		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'username', sortOrder: 'DESC', page: undefined});
	});

	it('should sort by name or email when the reader sorts those columns', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Name'}));
		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'name', sortOrder: 'ASC', page: undefined});

		await userEvent.click(screen.getByRole('button', {name: 'Email'}));
		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'email', sortOrder: 'ASC', page: undefined});
	});

	it('should return to the first page when the page size changes', async () => {
		const {screen, onSearchChange} = await renderPage({search: {page: 3}, totalItems: 200});

		await userEvent.click(screen.getByRole('combobox'));
		await userEvent.click(screen.getByRole('option', {name: '50'}));

		expect(onSearchChange).toHaveBeenCalledWith({pageSize: 50, page: undefined});
	});

	it('should create a user', async ({worker}) => {
		worker.use(
			mockCreateUserEndpoint({successResponse: HttpResponse.json(createUser({username: 'new.user'}))}),
			mockQueryUsersEndpoint({
				successResponse: HttpResponse.json({items: [createUser({username: 'new.user'})], page: {totalItems: 1}}),
			}),
		);

		const {screen} = await renderPage({users: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'new.user');
		await userEvent.fill(screen.getByLabelText('Password'), 'secret123');
		await userEvent.fill(screen.getByLabelText('Repeat password'), 'secret123');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		await expect.element(screen.getByText('User new.user created')).toBeVisible();
	});

	it("should show the backend's error detail when creating a user fails", async ({worker}) => {
		worker.use(
			mockCreateUserEndpoint({
				successResponse: HttpResponse.json(
					{
						type: 'about:blank',
						title: 'UNAVAILABLE',
						status: 503,
						detail: 'Expected to handle request, but there was a connection error with one of the brokers',
						instance: '/v2/users',
					},
					{status: 503},
				),
			}),
		);

		const {screen} = await renderPage({users: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'new.user');
		await userEvent.fill(screen.getByLabelText('Password'), 'secret123');
		await userEvent.fill(screen.getByLabelText('Repeat password'), 'secret123');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		await expect.element(screen.getByText('Failed to create user')).toBeVisible();
		await expect
			.element(screen.getByText('Expected to handle request, but there was a connection error with one of the brokers'))
			.toBeVisible();
	});

	it('should show a validation error when the passwords do not match', async () => {
		const {screen} = await renderPage({users: []});

		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'new.user');
		await userEvent.fill(screen.getByLabelText('Password'), 'secret123');
		await userEvent.fill(screen.getByLabelText('Repeat password'), 'different');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		await expect.element(screen.getByText('Passwords do not match')).toBeVisible();
	});

	it('should reject a username that does not match the default ID pattern', async () => {
		// given
		const {screen} = await renderPage({users: []});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'jane doe');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		// then
		await expect.element(screen.getByText('Please enter a valid username')).toBeVisible();
	});

	it('should name the configured pattern when a username does not match it', async () => {
		// given
		const {screen} = await renderPage({users: [], idPattern: '^[a-z]+$'});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'jane1');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		// then
		await expect
			.element(
				screen.getByText(
					'Must be at most 256 characters and match the ID pattern configured for this cluster: ^[a-z]+$',
				),
			)
			.toBeVisible();
	});

	it('should accept a username that a looser configured pattern allows', async ({worker}) => {
		// given
		worker.use(
			mockCreateUserEndpoint({
				schema: z.looseObject({username: z.literal('jane doe')}),
				failureResponse: HttpResponse.json({}, {status: 400}),
				successResponse: HttpResponse.json(createUser({username: 'jane doe'})),
			}),
			mockQueryUsersEndpoint({
				successResponse: HttpResponse.json({items: [createUser({username: 'jane doe'})], page: {totalItems: 1}}),
			}),
		);
		const {screen} = await renderPage({users: [], idPattern: '^[a-z ]+$'});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'jane doe');
		await userEvent.fill(screen.getByLabelText('Password'), 'secret123');
		await userEvent.fill(screen.getByLabelText('Repeat password'), 'secret123');
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		// then
		await expect.element(screen.getByRole('dialog')).not.toBeInTheDocument();
	});

	it('should edit a user', async ({worker}) => {
		const user = createUser({username: 'john.doe', name: 'John Doe'});
		worker.use(
			mockUpdateUserEndpoint({
				schema: updateUserRequestBodySchema.extend({name: z.literal('Johnny Doe')}),
				successResponse: HttpResponse.json({...user, name: 'Johnny Doe'}),
				failureResponse: new HttpResponse(null, {status: 400}),
			}),
			mockQueryUsersEndpoint({
				successResponse: HttpResponse.json({items: [{...user, name: 'Johnny Doe'}], page: {totalItems: 1}}),
			}),
		);

		const {screen} = await renderPage({users: [user]});

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Edit user'}));
		await userEvent.fill(screen.getByLabelText('Name'), 'Johnny Doe');
		await userEvent.click(screen.getByRole('button', {name: 'Update user'}));

		await expect.element(screen.getByText('User john.doe updated')).toBeVisible();
	});

	it('should delete a user', async ({worker}) => {
		const user = createUser({username: 'john.doe'});
		worker.use(
			mockDeleteUserEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockQueryUsersEndpoint({successResponse: HttpResponse.json({items: [], page: {totalItems: 0}})}),
		);

		const {screen} = await renderPage({users: [user]});

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete user'}));
		await userEvent.click(screen.getByRole('button', {name: 'Delete user'}).last());

		await expect.element(screen.getByText('User john.doe deleted')).toBeVisible();
	});

	it('should warn when a created user cannot be confirmed on the server', async ({worker}) => {
		// given
		worker.use(
			mockCreateUserEndpoint({successResponse: HttpResponse.json(createUser({username: 'new.user'}))}),
			mockQueryUsersEndpoint({successResponse: HttpResponse.json({}, {status: 503})}),
		);
		const {screen} = await renderPage({users: []});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}));
		await userEvent.fill(screen.getByLabelText('Username'), 'new.user');
		await userEvent.fill(screen.getByLabelText('Password'), 'secret123');
		await userEvent.fill(screen.getByLabelText('Repeat password'), 'secret123');
		vi.useFakeTimers();
		await userEvent.click(screen.getByRole('button', {name: 'Create user'}).last());

		// then
		await expect.element(screen.getByText('User new.user created')).toBeVisible();
		await expect
			.poll(async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return screen.getByText("Couldn't confirm the change took effect");
			})
			.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toBeVisible();
		await expect.element(screen.getByText('Refresh the page to see the latest state.')).toBeVisible();
	});

	it('should warn when a deleted user is still visible on the server', async ({worker}) => {
		// given
		const user = createUser({username: 'john.doe'});
		worker.use(
			mockDeleteUserEndpoint({successResponse: new HttpResponse(null, {status: 204})}),
			mockQueryUsersEndpoint({successResponse: HttpResponse.json({items: [user], page: {totalItems: 1}})}),
		);
		const {screen} = await renderPage({users: [user]});

		// when
		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete user'}));
		vi.useFakeTimers();
		await userEvent.click(screen.getByRole('button', {name: 'Delete user'}).last());

		// then
		await expect.element(screen.getByText('User john.doe deleted')).toBeVisible();
		await expect
			.poll(async () => {
				await vi.advanceTimersByTimeAsync(1000);
				return screen.getByText("Couldn't confirm the change took effect");
			})
			.toBeInTheDocument();
		await expect.element(screen.getByText("Couldn't confirm the change took effect")).toBeVisible();
	});

	it('should disable the delete confirmation while the deletion is pending', async ({worker}) => {
		const user = createUser({username: 'john.doe'});
		worker.use(mockDeleteUserEndpoint({successResponse: new HttpResponse(null, {status: 204}), delay: 'infinite'}));

		const {screen} = await renderPage({users: [user]});

		await userEvent.click(screen.getByRole('button', {name: 'Row actions'}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete user'}));
		const confirmButton = screen.getByRole('button', {name: 'Delete user'}).last();
		await userEvent.click(confirmButton);

		await expect.element(confirmButton).toBeDisabled();
		await expect.element(screen.getByRole('button', {name: 'Cancel'})).toBeDisabled();
	});
});
