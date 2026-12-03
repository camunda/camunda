/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {describe, expect, vi} from 'vitest';
import {render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {createMemoryHistory, createRootRoute, createRoute, createRouter, RouterProvider} from '@tanstack/react-router';
import type {DataTableColumn} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {useUrlSort} from './useUrlSort';

type Row = {id: string; name: string};

const COLUMNS: DataTableColumn<Row>[] = [
	{id: 'name', header: 'Name', enableSorting: true},
	{id: 'id', header: 'Id', enableSorting: true},
];

type TestProps = {
	columns?: DataTableColumn<Row>[];
	defaultSort?: {field: string; order?: 'ASC' | 'DESC'};
	onSort?: (sortKey: string, order: 'ASC' | 'DESC') => void;
};

async function renderUseUrlSort(props: TestProps = {}, initialEntry = '/') {
	function TestRouteComponent() {
		const {sortState, handleSortingChange} = useUrlSort({
			columns: props.columns ?? COLUMNS,
			defaultSort: props.defaultSort ?? {field: 'name', order: 'DESC'},
			onSort: props.onSort,
		});
		const activeSort = sortState[0];
		const activeSortLabel = activeSort === undefined ? 'none' : `${activeSort.id}:${activeSort.desc ? 'DESC' : 'ASC'}`;

		return (
			<div>
				<div>{`active sort ${activeSortLabel}`}</div>
				<button type="button" onClick={() => handleSortingChange([{id: 'name', desc: false}])}>
					Sort by Name
				</button>
				<button type="button" onClick={() => handleSortingChange([{id: 'id', desc: false}])}>
					Sort by Id
				</button>
			</div>
		);
	}

	const rootRoute = createRootRoute();
	const testRoute = createRoute({
		getParentRoute: () => rootRoute,
		path: '/',
		component: TestRouteComponent,
	});
	const router = createRouter({
		routeTree: rootRoute.addChildren([testRoute]),
		history: createMemoryHistory({initialEntries: [initialEntry]}),
		defaultPendingMinMs: 0,
	});

	await router.load();
	const screen = await render(<RouterProvider router={router} />);

	return {screen, router};
}

describe('useUrlSort', () => {
	it('uses the default sort when no sort param is present', async () => {
		const {screen} = await renderUseUrlSort();

		await expect.element(screen.getByText('active sort name:DESC')).toBeVisible();
	});

	it('uses the URL sort when it references a sortable column', async () => {
		const {screen} = await renderUseUrlSort({}, '/?sort=id%2BASC');

		await expect.element(screen.getByText('active sort id:ASC')).toBeVisible();
	});

	it('shows no active sort when the URL field is unknown', async () => {
		const {screen} = await renderUseUrlSort({}, '/?sort=unknown%2BASC');

		await expect.element(screen.getByText('active sort none')).toBeVisible();
	});

	it('clears sort state when a URL-sorted column becomes unavailable', async () => {
		function TestRouteComponent() {
			const [showIdColumn, setShowIdColumn] = useState(true);
			const columns: DataTableColumn<Row>[] = showIdColumn ? COLUMNS : [COLUMNS[0]!];
			const {sortState} = useUrlSort({
				columns,
				defaultSort: {field: 'name', order: 'DESC'},
			});
			const activeSort = sortState[0];
			const activeSortLabel =
				activeSort === undefined ? 'none' : `${activeSort.id}:${activeSort.desc ? 'DESC' : 'ASC'}`;

			return (
				<div>
					<div>{`active sort ${activeSortLabel}`}</div>
					<button type="button" onClick={() => setShowIdColumn(false)}>
						Hide Id column
					</button>
				</div>
			);
		}

		const rootRoute = createRootRoute();
		const testRoute = createRoute({
			getParentRoute: () => rootRoute,
			path: '/',
			component: TestRouteComponent,
		});
		const router = createRouter({
			routeTree: rootRoute.addChildren([testRoute]),
			history: createMemoryHistory({initialEntries: ['/?sort=id%2BASC']}),
			defaultPendingMinMs: 0,
		});

		await router.load();
		const screen = await render(<RouterProvider router={router} />);

		await expect.element(screen.getByText('active sort id:ASC')).toBeVisible();
		await userEvent.click(screen.getByRole('button', {name: 'Hide Id column'}));
		await expect.element(screen.getByText('active sort none')).toBeVisible();
	});

	it('toggles the active column order and writes the URL param', async () => {
		const onSort = vi.fn();
		const {screen, router} = await renderUseUrlSort({onSort});

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Name'}));

		await expect.element(screen.getByText('active sort name:ASC')).toBeVisible();
		expect(onSort).toHaveBeenCalledWith('name', 'ASC');
		expect(router.state.location.search).toEqual({sort: 'name+ASC'});
	});

	it('activates another column in descending order', async () => {
		const onSort = vi.fn();
		const {screen, router} = await renderUseUrlSort({onSort});

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Id'}));

		await expect.element(screen.getByText('active sort id:DESC')).toBeVisible();
		expect(onSort).toHaveBeenCalledWith('id', 'DESC');
		expect(router.state.location.search).toEqual({sort: 'id+DESC'});
	});

	it('uses the default sort order when reactivating the default column', async () => {
		const {screen, router} = await renderUseUrlSort({defaultSort: {field: 'name', order: 'ASC'}}, '/?sort=id%2BASC');

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Name'}));

		await expect.element(screen.getByText('active sort name:ASC')).toBeVisible();
		expect(router.state.location.search).toEqual({sort: 'name+ASC'});
	});
});
