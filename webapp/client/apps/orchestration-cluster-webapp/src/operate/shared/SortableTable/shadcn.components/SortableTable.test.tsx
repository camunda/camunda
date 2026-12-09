/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useState} from 'react';
import {describe, expect, vi} from 'vitest';
import {render} from 'vitest-browser-react';
import {userEvent} from 'vitest/browser';
import {createMemoryHistory, createRootRoute, createRoute, createRouter, RouterProvider} from '@tanstack/react-router';
import type {DataTableColumn} from '@camunda/design-system';
import {it} from '#/vitest-modules/test-extend';
import {SortableTable} from './SortableTable';

type Row = {id: string; name: string};
type SortableColumn = DataTableColumn<Row> & {id: string};

const ROWS: Row[] = [
	{id: 'row-1', name: 'Order process'},
	{id: 'row-2', name: 'Shipping process'},
];

const COLUMNS: SortableColumn[] = [
	{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
	{id: 'id', header: 'Id', cell: ({row}) => row.original.id},
];

type DistributivePartial<T> = T extends unknown ? Partial<T> : never;
type RenderOverrides = DistributivePartial<React.ComponentProps<typeof SortableTable<Row>>>;

type RenderOptions = {
	initialEntry?: string;
	replacementColumns?: SortableColumn[];
};

async function renderTable(
	overrides: RenderOverrides = {},
	{initialEntry = '/', replacementColumns}: RenderOptions = {},
) {
	const props = {
		columns: COLUMNS,
		defaultSort: {field: 'name', order: 'ASC' as const},
		rows: ROWS,
		rowKey: (row: Row) => row.id,
		ariaLabel: 'Process instances',
		'data-testid': 'table',
		...overrides,
	} as React.ComponentProps<typeof SortableTable<Row>>;
	let setRowsState: ((rows: Row[]) => void) | undefined;
	let setIsFetchingState: ((isFetching: boolean) => void) | undefined;
	let setIsFetchingPreviousPageState: ((isFetchingPreviousPage: boolean) => void) | undefined;
	let setIsFetchingNextPageState: ((isFetchingNextPage: boolean) => void) | undefined;
	function TestRouteComponent() {
		const [columns, setColumns] = useState(props.columns);
		const [rows, setRows] = useState(props.rows);
		const [isFetching, setIsFetching] = useState(props.isFetching);
		const [isFetchingPreviousPage, setIsFetchingPreviousPage] = useState(props.isFetchingPreviousPage);
		const [isFetchingNextPage, setIsFetchingNextPage] = useState(props.isFetchingNextPage);
		useEffect(() => {
			setRowsState = setRows;
			setIsFetchingState = setIsFetching;
			setIsFetchingPreviousPageState = setIsFetchingPreviousPage;
			setIsFetchingNextPageState = setIsFetchingNextPage;
		}, []);
		return (
			<>
				{replacementColumns !== undefined && (
					<button
						type="button"
						onMouseDown={(event) => event.preventDefault()}
						onClick={() => setColumns(replacementColumns)}
					>
						Replace columns
					</button>
				)}
				<SortableTable<Row>
					{...props}
					columns={columns}
					rows={rows}
					isFetching={isFetching}
					isFetchingPreviousPage={isFetchingPreviousPage}
					isFetchingNextPage={isFetchingNextPage}
				/>
			</>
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

	function setRows(rows: Row[]) {
		setRowsState?.(rows);
	}

	function setIsFetchingPreviousPage(isFetchingPreviousPage: boolean) {
		setIsFetchingPreviousPageState?.(isFetchingPreviousPage);
	}

	function setIsFetchingNextPage(isFetchingNextPage: boolean) {
		setIsFetchingNextPageState?.(isFetchingNextPage);
	}

	function setIsFetching(isFetching: boolean) {
		setIsFetchingState?.(isFetching);
	}

	return {...screen, router, setRows, setIsFetchingPreviousPage, setIsFetchingNextPage, setIsFetching};
}

describe('<SortableTable />', () => {
	it('should render every row and column', async () => {
		const screen = await renderTable();

		await expect.element(screen.getByText('Order process')).toBeVisible();
		await expect.element(screen.getByText('Shipping process')).toBeVisible();
		await expect.element(screen.getByText('row-1')).toBeVisible();
	});

	it('should call onRowClick with the clicked row', async () => {
		const onRowClick = vi.fn();
		const screen = await renderTable({onRowClick});

		await userEvent.click(screen.getByText('Shipping process'));

		expect(onRowClick).toHaveBeenCalledExactlyOnceWith(ROWS[1]);
	});

	it('should reveal the expansion content of a row when its toggle is clicked', async () => {
		const screen = await renderTable({
			expansion: (row) => <div>{`Details of ${row.name}`}</div>,
			expandRowLabel: 'Expand row',
			collapseRowLabel: 'Collapse row',
		});

		await userEvent.click(screen.getByRole('button', {name: 'Expand row'}).first());

		await expect.element(screen.getByText('Details of Order process')).toBeVisible();
		await expect.element(screen.getByText('Details of Shipping process')).not.toBeInTheDocument();
	});

	it('should expose ariaLabel as an accessible name on the table', async () => {
		const screen = await renderTable({ariaLabel: 'Process instances'});

		await expect.element(screen.getByRole('table', {name: 'Process instances'})).toBeVisible();
	});

	it('should render the caller-provided empty state inside the table when there are no rows', async () => {
		const screen = await renderTable({rows: [], emptyState: <div data-testid="empty-state">Nothing here</div>});

		await expect.element(screen.getByTestId('empty-state')).toBeVisible();
		await expect.element(screen.getByText('Name')).toBeVisible();
	});

	it('should hide the table header when hideHeaderWhenEmpty is set and there are no rows', async () => {
		const screen = await renderTable({
			rows: [],
			emptyState: <div data-testid="empty-state">Nothing here</div>,
			hideHeaderWhenEmpty: true,
		});

		await expect.element(screen.getByTestId('empty-state')).toBeVisible();
		await expect.element(screen.getByText('Name')).not.toBeInTheDocument();
	});

	it('should show a loading overlay while refetching with existing rows', async () => {
		const screen = await renderTable({isFetching: true});

		await expect.element(screen.getByTestId('table-loading-overlay')).toBeVisible();
	});

	it('should show the design system skeleton rows instead of the overlay on the initial load (no rows yet)', async () => {
		const screen = await renderTable({isFetching: true, rows: []});

		await expect.element(screen.getByRole('table', {name: 'Process instances'})).toHaveAttribute('aria-busy', 'true');
		await expect.element(screen.getByTestId('table-loading-overlay')).not.toBeInTheDocument();
	});

	it('should mark the default column as sorted ascending with no sort param in the URL', async () => {
		const screen = await renderTable();

		const nameHeaderCell = screen.getByRole('cell', {name: 'Sort by Name'});
		await expect.element(nameHeaderCell).toHaveAttribute('aria-sort', 'ascending');
	});

	it('should expose sortable header buttons as "Sort by {label}" and show that text in a tooltip', async () => {
		const screen = await renderTable();
		const nameSortButton = screen.getByRole('button', {name: 'Sort by Name'});

		await expect.element(nameSortButton).toBeVisible();
		await userEvent.hover(nameSortButton);
		await expect.element(screen.getByRole('tooltip')).toHaveTextContent('Sort by Name');
	});

	it('should toggle the active column between ascending and descending on repeated clicks', async () => {
		const screen = await renderTable();
		const nameSortButton = screen.getByRole('button', {name: 'Sort by Name'});

		await userEvent.click(nameSortButton);

		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'descending');
		expect(screen.router.state.location.search).toEqual({sort: 'name+DESC'});

		await userEvent.click(nameSortButton);

		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'ascending');
		expect(screen.router.state.location.search).toEqual({sort: 'name+ASC'});
	});

	it('should start a non-default sortable column descending on first click', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
			{id: 'id', header: 'Id', enableSorting: true, cell: ({row}) => row.original.id},
		];
		const screen = await renderTable({columns});

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Id'}));

		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).toHaveAttribute('aria-sort', 'descending');
		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'none');
	});

	it('should reactivate the default column in ascending order after sorting another column', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
			{id: 'id', header: 'Id', enableSorting: true, cell: ({row}) => row.original.id},
		];
		const screen = await renderTable({columns});

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Id'}));
		await userEvent.click(screen.getByRole('button', {name: 'Sort by Name'}));

		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'ascending');
		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).toHaveAttribute('aria-sort', 'none');
	});

	it('should sort the clicked header when shift-clicking another sortable column', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
			{id: 'id', header: 'Id', enableSorting: true, cell: ({row}) => row.original.id},
		];
		const screen = await renderTable({columns});

		await userEvent.click(screen.getByRole('button', {name: 'Sort by Id'}), {modifiers: ['Shift']});

		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).toHaveAttribute('aria-sort', 'descending');
		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'none');
	});

	it('should clear the active sort when the URL-sorted column is removed from the columns', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
			{id: 'id', header: 'Id', enableSorting: true, cell: ({row}) => row.original.id},
		];
		const screen = await renderTable(
			{columns},
			{
				initialEntry: '/?sort=id%2BASC',
				replacementColumns: [{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name}],
			},
		);

		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).toHaveAttribute('aria-sort', 'ascending');

		await userEvent.click(screen.getByRole('button', {name: 'Replace columns'}));

		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'none');
		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).not.toBeInTheDocument();
	});

	it('should not render a sort button for a column without a sortKey', async () => {
		const screen = await renderTable();

		await expect.element(screen.getByRole('table', {name: 'Process instances'})).toBeVisible();
		await expect.element(screen.getByRole('button', {name: 'Id'})).not.toBeInTheDocument();
	});

	it('should reflect the URL sort param for a non-default column', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', enableSorting: true, cell: ({row}) => row.original.name},
			{id: 'id', header: 'Id', enableSorting: true, cell: ({row}) => row.original.id},
		];
		const screen = await renderTable(
			{columns, defaultSort: {field: 'name', order: 'DESC'}},
			{initialEntry: '/?sort=id%2BASC'},
		);

		await expect.element(screen.getByRole('cell', {name: 'Sort by Id'})).toHaveAttribute('aria-sort', 'ascending');
		await expect.element(screen.getByRole('cell', {name: 'Sort by Name'})).toHaveAttribute('aria-sort', 'none');
	});

	it('should keep focus in a cell control when column definitions are replaced', async () => {
		const columns: RenderOverrides['columns'] = [
			{id: 'name', header: 'Name', cell: ({row}) => <button type="button">{row.original.name}</button>},
		];
		const screen = await renderTable(
			{columns},
			{
				replacementColumns: [
					{id: 'name', header: 'Name', cell: ({row}) => <button type="button">{row.original.name}</button>},
				],
			},
		);
		const rowButton = screen.getByRole('button', {name: 'Order process'});

		await userEvent.click(rowButton);
		await expect.element(rowButton).toHaveFocus();

		await userEvent.click(screen.getByRole('button', {name: 'Replace columns'}));
		await expect.element(screen.getByRole('button', {name: 'Order process'})).toHaveFocus();
	});

	describe('row selection', () => {
		function renderWithSelection(overrides: RenderOverrides = {}) {
			return renderTable({
				selectionType: 'checkbox',
				selectAllLabel: 'Select all rows',
				selectRowLabel: (rowId) => `Select row ${rowId}`,
				checkIsAllSelected: () => false,
				checkIsIndeterminate: () => false,
				checkIsRowSelected: () => false,
				selectedCount: 0,
				onSelectAll: vi.fn(),
				onSelect: vi.fn(),
				onReset: vi.fn(),
				...overrides,
			});
		}

		it('should render a checkbox per row plus a select-all checkbox', async () => {
			const screen = await renderWithSelection();

			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeVisible();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row row-1'})).toBeVisible();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row row-2'})).toBeVisible();
		});

		it('should call onSelect with the row id when a row checkbox is clicked', async () => {
			const onSelect = vi.fn();
			const screen = await renderWithSelection({onSelect});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row row-1'}));

			expect(onSelect).toHaveBeenCalledWith('row-1');
		});

		it('should call onSelectAll when the select-all checkbox is clicked', async () => {
			const onSelectAll = vi.fn();
			const screen = await renderWithSelection({onSelectAll});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}));

			expect(onSelectAll).toHaveBeenCalled();
		});

		it("should reflect checkIsRowSelected's value per row independently of checkIsAllSelected", async () => {
			const screen = await renderWithSelection({checkIsRowSelected: (rowId) => rowId === 'row-1'});

			await expect.element(screen.getByRole('checkbox', {name: 'Select row row-1'})).toBeChecked();
			await expect.element(screen.getByRole('checkbox', {name: 'Select row row-2'})).not.toBeChecked();
		});
	});

	describe('batch actions', () => {
		function renderWithBatchActions(overrides: RenderOverrides = {}) {
			return renderTable({
				selectionType: 'checkbox',
				selectAllLabel: 'Select all rows',
				selectRowLabel: (rowId) => `Select row ${rowId}`,
				checkIsAllSelected: () => false,
				checkIsIndeterminate: () => false,
				checkIsRowSelected: (rowId) => rowId === 'row-1',
				selectedCount: 1,
				onSelectAll: vi.fn(),
				onSelect: vi.fn(),
				onReset: vi.fn(),
				selectionCountLabel: '12 items selected',
				batchActionsLabel: 'Bulk actions',
				batchActionsCancelLabel: 'Discard',
				batchActions: [{id: 'delete', label: 'Delete', variant: 'destructive', onClick: vi.fn()}],
				...overrides,
			});
		}

		it('should show the caller-provided count and the actions while rows are selected', async () => {
			const screen = await renderWithBatchActions();

			await expect.element(screen.getByRole('toolbar', {name: 'Bulk actions'})).toBeVisible();
			await expect.element(screen.getByText('12 items selected')).toBeVisible();
			await expect.element(screen.getByRole('button', {name: 'Delete'})).toBeVisible();
		});

		it('should not show the batch bar when no row is selected', async () => {
			const screen = await renderWithBatchActions({checkIsRowSelected: () => false, selectedCount: 0});

			await expect.element(screen.getByRole('table', {name: 'Process instances'})).toBeVisible();
			await expect.element(screen.getByRole('toolbar', {name: 'Bulk actions'})).not.toBeInTheDocument();
		});

		it('should call the action when it is clicked', async () => {
			const onClick = vi.fn();
			const screen = await renderWithBatchActions({batchActions: [{id: 'delete', label: 'Delete', onClick}]});

			await userEvent.click(screen.getByRole('button', {name: 'Delete'}));

			expect(onClick).toHaveBeenCalledOnce();
		});

		it('should show the select-all checkbox as partial when every loaded row is selected but matches outside are not', async () => {
			const screen = await renderWithBatchActions({
				checkIsRowSelected: () => true,
				checkIsAllSelected: () => false,
				checkIsIndeterminate: () => true,
				selectedCount: 2,
			});

			await expect
				.element(screen.getByRole('checkbox', {name: 'Select all rows'}))
				.toHaveAttribute('aria-checked', 'mixed');
		});

		it('should show the select-all checkbox as checked once a partial selection becomes the whole result set', async () => {
			let isAllSelected = false;
			const screen = await renderWithBatchActions({
				checkIsRowSelected: () => true,
				checkIsAllSelected: () => isAllSelected,
				checkIsIndeterminate: () => !isAllSelected,
				selectedCount: 2,
				onSelectAll: () => {
					isAllSelected = true;
				},
			});
			await expect
				.element(screen.getByRole('checkbox', {name: 'Select all rows'}))
				.toHaveAttribute('aria-checked', 'mixed');

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}));

			screen.setRows([...ROWS]);

			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeChecked();
		});

		it('should show the select-all checkbox as checked when the whole result set is selected', async () => {
			const screen = await renderWithBatchActions({
				checkIsRowSelected: () => true,
				checkIsAllSelected: () => true,
				checkIsIndeterminate: () => false,
				selectedCount: 2,
			});

			await expect.element(screen.getByRole('checkbox', {name: 'Select all rows'})).toBeChecked();
		});

		it('should only toggle the row when the last unselected loaded row is checked', async () => {
			const onSelectAll = vi.fn();
			const onSelect = vi.fn();
			const screen = await renderWithBatchActions({
				checkIsRowSelected: (rowId) => rowId === 'row-1',
				checkIsIndeterminate: () => true,
				selectedCount: 1,
				onSelectAll,
				onSelect,
			});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row row-2'}));

			expect(onSelect).toHaveBeenCalledWith('row-2');
			expect(onSelectAll).not.toHaveBeenCalled();
		});

		it('should select all matching rows when the partial select-all is clicked with every loaded row selected', async () => {
			const onSelectAll = vi.fn();
			const onReset = vi.fn();
			const screen = await renderWithBatchActions({
				checkIsRowSelected: () => true,
				checkIsAllSelected: () => false,
				checkIsIndeterminate: () => true,
				selectedCount: 2,
				onSelectAll,
				onReset,
			});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}));

			expect(onSelectAll).toHaveBeenCalled();
			expect(onReset).not.toHaveBeenCalled();
		});

		it('should select all matching rows when select-all is clicked with one loaded row left unselected', async () => {
			const onSelectAll = vi.fn();
			const onSelect = vi.fn();
			const screen = await renderWithBatchActions({
				checkIsRowSelected: (rowId) => rowId === 'row-1',
				checkIsIndeterminate: () => true,
				selectedCount: 1,
				onSelectAll,
				onSelect,
			});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}));

			expect(onSelectAll).toHaveBeenCalled();
			expect(onSelect).not.toHaveBeenCalled();
		});

		it('should keep selected rows that are not loaded when the last selected loaded row is unchecked', async () => {
			const onReset = vi.fn();
			const onSelect = vi.fn();
			const screen = await renderWithBatchActions({
				checkIsRowSelected: (rowId) => rowId === 'row-1',
				selectedCount: 5,
				onReset,
				onSelect,
			});

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select row row-1'}));

			expect(onSelect).toHaveBeenCalledWith('row-1');
			expect(onReset).not.toHaveBeenCalled();
		});

		it('should clear a global selection when select-all is clicked while a next page is loading', async () => {
			const onSelectAll = vi.fn();
			const onReset = vi.fn();
			const screen = await renderWithBatchActions({
				isFetchingNextPage: true,
				onVerticalScrollEndReach: vi.fn(),
				checkIsRowSelected: () => true,
				checkIsAllSelected: () => true,
				selectedCount: 100,
				onSelectAll,
				onReset,
			});

			await expect.element(screen.getByRole('table')).toHaveAttribute('aria-busy', 'true');

			await userEvent.click(screen.getByRole('checkbox', {name: 'Select all rows'}));

			expect(onReset).toHaveBeenCalledOnce();
			expect(onSelectAll).not.toHaveBeenCalled();
		});

		it('should reset the whole selection when discard is clicked', async () => {
			const onReset = vi.fn();
			const onSelect = vi.fn();
			const screen = await renderWithBatchActions({
				checkIsRowSelected: (rowId) => rowId === 'row-1',
				selectedCount: 1,
				onReset,
				onSelect,
			});

			await userEvent.click(screen.getByRole('button', {name: 'Discard'}));

			expect(onReset).toHaveBeenCalledOnce();
			expect(onSelect).not.toHaveBeenCalled();
		});

		it('should keep the batch bar visible while selected rows are not loaded', async () => {
			const screen = await renderWithBatchActions({checkIsRowSelected: () => false, selectedCount: 5});

			await expect.element(screen.getByRole('toolbar', {name: 'Bulk actions'})).toBeVisible();
		});
	});

	describe('infinite scroll', () => {
		const MANY_ROWS: Row[] = Array.from({length: 60}, (_, index) => ({id: `row-${index}`, name: `Process ${index}`}));

		it('should keep the header fixed at the top of the scroll container while the rows scroll', async () => {
			const screen = await renderTable({
				rows: MANY_ROWS,
				onVerticalScrollStartReach: vi.fn(),
				onVerticalScrollEndReach: vi.fn(),
				className: 'h-80',
			});

			await userEvent.wheel(screen.getByRole('table', {name: 'Process instances'}), {delta: {y: 5000}});

			await expect.element(screen.getByRole('row', {name: /^Process 0 /})).not.toBeInViewport();
			await expect.element(screen.getByRole('row', {name: 'Sort by Name Id'})).toBeInViewport({ratio: 1});
		});

		it('should call onVerticalScrollStartReach when the top of the table is in view', async () => {
			const onVerticalScrollStartReach = vi.fn();

			await renderTable({
				rows: MANY_ROWS,
				onVerticalScrollStartReach,
				onVerticalScrollEndReach: vi.fn(),
				className: 'h-80',
			});

			await expect.poll(() => onVerticalScrollStartReach).toHaveBeenCalled();
		});

		it('should call onVerticalScrollEndReach when the last row is scrolled into view', async () => {
			const onVerticalScrollEndReach = vi.fn();
			const screen = await renderTable({
				rows: MANY_ROWS,
				onVerticalScrollStartReach: vi.fn(),
				onVerticalScrollEndReach,
				hasPreviousPage: false,
				className: 'h-80',
			});

			await userEvent.wheel(screen.getByRole('table', {name: 'Process instances'}), {delta: {y: 5000}});

			await expect.poll(() => onVerticalScrollEndReach).toHaveBeenCalled();
		});

		it('should render a single skeleton row instead of the whole-table overlay while fetching the next page', async () => {
			const screen = await renderTable({onVerticalScrollEndReach: vi.fn()});

			screen.setIsFetchingNextPage(true);

			await expect.element(screen.getByRole('table', {name: 'Process instances'})).toHaveAttribute('aria-busy', 'true');
			await expect.element(screen.getByText('Order process')).toBeVisible();
			await expect.element(screen.getByText('Shipping process')).toBeVisible();
			await expect.element(screen.getByTestId('table-loading-overlay')).not.toBeInTheDocument();
		});
	});
});
