/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {QueryClient, QueryClientProvider} from '@tanstack/react-query';
import {TooltipProvider, Toaster, toast} from '@camunda/design-system';
import {cleanup, render} from 'vitest-browser-react';
import {describe, expect, vi, afterEach} from 'vitest';
import {it} from '#/vitest-modules/test-extend';
import {userEvent} from 'vitest/browser';
import type {MappingRule} from '@camunda/camunda-api-zod-schemas/8.11';
import {createMappingRule} from '#/shared-test-modules/api-mocks/mapping-rules';
import {AdminMappingRulesPage, type AdminMappingRulesPageProps} from './AdminMappingRulesPage';

function getWrapper() {
	const queryClient = new QueryClient({defaultOptions: {queries: {retry: false}}});

	const Wrapper: React.FC<{children: React.ReactNode}> = ({children}) => (
		<QueryClientProvider client={queryClient}>
			<TooltipProvider>{children}</TooltipProvider>
			<Toaster />
		</QueryClientProvider>
	);

	return Wrapper;
}

async function renderPage(overrides: Partial<AdminMappingRulesPageProps> = {}) {
	const onSearchChange = vi.fn();
	const screen = await render(
		<AdminMappingRulesPage
			idPattern={null}
			mappingRules={[createMappingRule()]}
			totalItems={1}
			search={{}}
			onSearchChange={onSearchChange}
			{...overrides}
		/>,
		{wrapper: getWrapper()},
	);

	return {screen, onSearchChange};
}

describe('<AdminMappingRulesPage />', () => {
	afterEach(async () => {
		vi.useRealTimers();
		await cleanup();
		toast.dismiss();
	});

	it('should offer to create the first mapping rule when there are no mapping rules', async () => {
		const {screen} = await renderPage({mappingRules: [], totalItems: 0});

		await expect.element(screen.getByText('No mapping rules created yet')).toBeVisible();
		await expect.element(screen.getByRole('link', {name: 'Learn more about mapping rules'})).toBeVisible();

		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.element(screen.getByRole('dialog')).toBeVisible();
	});

	it('should keep the table when a search finds no mapping rules', async () => {
		const {screen} = await renderPage({mappingRules: [], totalItems: 0, search: {search: 'nothing'}});

		await expect.element(screen.getByRole('searchbox')).toBeVisible();
		await expect.element(screen.getByText('No mapping rules created yet')).not.toBeInTheDocument();
	});

	it('should list the mapping rules', async () => {
		const {screen} = await renderPage({
			mappingRules: [
				createMappingRule({
					mappingRuleId: 'my-rule',
					name: 'My rule',
					claimName: 'email',
					claimValue: 'demo@example.com',
				}),
			],
		});

		await expect.element(screen.getByRole('cell', {name: 'my-rule'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'My rule'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'email'})).toBeVisible();
		await expect.element(screen.getByRole('cell', {name: 'demo@example.com'})).toBeVisible();
	});

	it('should search by mapping rule ID once the reader stops typing', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});

		await userEvent.fill(screen.getByRole('searchbox'), 'my-rule');

		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'my-rule', page: undefined});
	});

	it('should not overwrite newer input when a stale search term is applied', async () => {
		const {screen, onSearchChange} = await renderPage();
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});
		const searchBox = screen.getByRole('searchbox');

		await userEvent.fill(searchBox, 'a');
		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: 'a', page: undefined});
		await userEvent.fill(searchBox, 'ab');

		// Simulates the route applying the debounced "a" navigation while the reader kept typing.
		await screen.rerender(
			<AdminMappingRulesPage
				idPattern={null}
				mappingRules={[createMappingRule()]}
				totalItems={1}
				search={{search: 'a'}}
				onSearchChange={() => {}}
			/>,
		);

		await expect.element(searchBox).toHaveValue('ab');
	});

	it('should clear the mapping rule ID filter', async () => {
		const {screen, onSearchChange} = await renderPage({search: {search: 'my-rule'}});
		vi.useFakeTimers({toFake: ['setTimeout', 'clearTimeout']});

		await userEvent.click(screen.getByRole('button', {name: /clear/i}));

		await vi.advanceTimersByTimeAsync(500);
		expect(onSearchChange).toHaveBeenCalledWith({search: undefined, page: undefined});
	});

	it('should reverse the mapping rule ID order when the reader sorts the column', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Mapping rule ID'}));

		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'mappingRuleId', sortOrder: 'DESC', page: undefined});
	});

	it('should sort by name, claim name, or claim value when the reader sorts those columns', async () => {
		const {screen, onSearchChange} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Name'}));
		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'name', sortOrder: 'ASC', page: undefined});

		await userEvent.click(screen.getByRole('button', {name: 'Claim name'}));
		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'claimName', sortOrder: 'ASC', page: undefined});

		await userEvent.click(screen.getByRole('button', {name: 'Claim value'}));
		expect(onSearchChange).toHaveBeenCalledWith({sortField: 'claimValue', sortOrder: 'ASC', page: undefined});
	});

	it('should return to the first page when the page size changes', async () => {
		const {screen, onSearchChange} = await renderPage({search: {page: 3}, totalItems: 200});

		await userEvent.click(screen.getByRole('combobox'));
		await userEvent.click(screen.getByRole('option', {name: '50'}));

		expect(onSearchChange).toHaveBeenCalledWith({pageSize: 50, page: undefined});
	});

	it('should open the add mapping rule modal from the page header', async () => {
		const {screen} = await renderPage();

		await userEvent.click(screen.getByRole('button', {name: 'Create mapping rule'}));

		await expect.element(screen.getByRole('heading', {name: 'Create new mapping rule'})).toBeVisible();
	});

	it('should open the edit modal for a mapping rule with its fields prefilled', async () => {
		const mappingRule: MappingRule = createMappingRule({mappingRuleId: 'my-rule', name: 'My rule'});
		const {screen} = await renderPage({mappingRules: [mappingRule]});

		await userEvent.click(screen.getByRole('button', {name: /row actions/i}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Edit'}));

		await expect.element(screen.getByRole('heading', {name: 'Edit mapping rule'})).toBeVisible();
		await expect.element(screen.getByRole('textbox', {name: 'Mapping rule name'})).toHaveValue('My rule');
	});

	it('should open the delete confirmation for a mapping rule', async () => {
		const mappingRule: MappingRule = createMappingRule({name: 'My rule'});
		const {screen} = await renderPage({mappingRules: [mappingRule]});

		await userEvent.click(screen.getByRole('button', {name: /row actions/i}));
		await userEvent.click(screen.getByRole('menuitem', {name: 'Delete'}));

		await expect.element(screen.getByRole('heading', {name: 'Delete mapping rule'})).toBeVisible();
		await expect.element(screen.getByRole('alertdialog').getByText('My rule')).toBeVisible();
	});
});
