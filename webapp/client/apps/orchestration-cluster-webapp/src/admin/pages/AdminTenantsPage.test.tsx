/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {toast} from '@camunda/design-system';
import {cleanup, render} from 'vitest-browser-react';
import {describe, expect, vi, afterEach} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {createAdminPageWrapper} from '#/vitest-modules/admin-page-wrapper';
import {userEvent} from 'vitest/browser';
import {createTenant} from '#/shared-test-modules/api-mocks/tenants';
import {AdminTenantsPage, type AdminTenantsPageProps} from './AdminTenantsPage';

async function renderPage(overrides: Partial<AdminTenantsPageProps> = {}) {
	const onSearchChange = vi.fn();
	const screen = await render(
		<AdminTenantsPage
			tenants={[createTenant()]}
			totalItems={1}
			search={{}}
			onSearchChange={onSearchChange}
			{...overrides}
		/>,
		{wrapper: createAdminPageWrapper()},
	);

	return {screen, onSearchChange};
}

describe('<AdminTenantsPage />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should offer to create the first tenant when there are no tenants', async () => {
		const {screen} = await renderPage({tenants: [], totalItems: 0});

		await expect.element(screen.getByText('No tenants created yet')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'Learn more about tenants'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Create tenant'}));

		await expect.element(screen.getByRole('dialog')).toBeVisible();
	});

	it('should keep the table when a search finds no tenants', async () => {
		const {screen} = await renderPage({tenants: [], totalItems: 0, search: {search: 'nothing'}});

		await expect.element(screen.getByRole('searchbox')).toBeVisible();
		await expect.element(screen.getByText('No tenants created yet')).not.toBeInTheDocument();
	});

	it('should list the tenants', async () => {
		const {screen} = await renderPage({
			tenants: [createTenant({tenantId: 'tenant-a', name: 'Tenant A'})],
		});

		await expect.element(screen.getByRole('cell', {name: 'tenant-a'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'Tenant A'})).toBeVisible();
	});

	it('should link each row to its tenant', async () => {
		const {screen} = await renderPage({tenants: [createTenant({tenantId: 'ops/1'})]});

		await expect.element(screen.getByRole('link', {name: 'ops/1'})).toHaveAttribute('href', '/admin/tenants/ops%2F1');
	});

	it('should search by tenant ID once the reader stops typing', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});

		await userEvent.fill(screen.getByRole('searchbox'), 'tenant-a');

		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'tenant-a', page: undefined});
	});

	it('should not overwrite newer input when a stale search term is applied', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const searchBox = screen.getByRole('searchbox');

		await userEvent.fill(searchBox, 'a');
		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'a', page: undefined});
		await userEvent.fill(searchBox, 'ab');

		await screen.rerender(
			<AdminTenantsPage tenants={[createTenant()]} totalItems={1} search={{search: 'a'}} onSearchChange={() => {}} />,
		);

		await expect.element(searchBox).toHaveValue('ab');
	});

	it('should reverse the tenant ID order when the reader sorts the column', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Tenant ID'}));

		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'tenantId', sortOrder: 'DESC', page: undefined});
	});

	it('should return to the first page when the page size changes', async () => {
		const {screen, onSearchChange} = await renderPage({search: {page: 3}, totalItems: 200});

		await userEvent.click(screen.getByRole('combobox'));
		await userEvent.click(screen.getByRole('option', {name: '50'}));

		expect(onSearchChange).toHaveBeenCalledWith({pageSize: 50, page: undefined});
	});

	it('should open the create tenant modal from the page header', async () => {
		const {screen} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Create tenant'}));

		await expect.element(screen.getByRole('heading', {name: 'Create new tenant'})).toBeVisible();
	});

	it('should open the edit modal for a tenant with its fields prefilled', async () => {
		const {screen} = await renderPage({
			tenants: [createTenant({tenantId: 'tenant-a', name: 'Tenant A'})],
		});

		await userEvent.click(screen.getByRole('button', {name: /row actions/i}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Edit'}));

		await expect.element(screen.getByRole('heading', {name: 'Edit tenant'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Tenant name'})).toHaveValue('Tenant A');
	});

	it('should open the delete confirmation for a tenant', async () => {
		const {screen} = await renderPage({tenants: [createTenant({name: 'Tenant A'})]});

		await userEvent.click(screen.getByRole('button', {name: /row actions/i}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete'}));

		await expect.element(screen.getByRole('heading', {name: 'Delete tenant'})).toBeVisible();
		await expect.element(screen.getByRole('alertdialog').getByText('Tenant A')).toBeVisible();
	});

	it('should not offer edit or delete for the default tenant', async () => {
		const {screen} = await renderPage({
			tenants: [
				createTenant({tenantId: '<default>', name: 'Default'}),
				createTenant({tenantId: 'tenant-a', name: 'Tenant A'}),
			],
		});

		await expect.element(screen.getByRole('button', {name: /row actions/i})).toHaveLength(1);
	});
});
