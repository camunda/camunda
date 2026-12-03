/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect, useMemo, useRef} from 'react';
import {DataTable, Tooltip, TooltipContent, TooltipTrigger, type DataTableColumn} from '@camunda/design-system';
import {useTranslation} from 'react-i18next';
import {cn} from '#/shared/cn';
import {useUrlSort} from './useUrlSort';
type TableSize = 'xs' | 'sm' | 'md' | 'lg' | 'xl';
type SortableTableColumn<TRow> = DataTableColumn<TRow> & {id: string};

type BaseProps<TRow> = {
	columns: SortableTableColumn<TRow>[];
	rows: TRow[];
	rowKey: (row: TRow) => string;
	/**
	 * Accessible name for the underlying `<table>` (forwarded as `DataTable`'s `aria-label`).
	 * Required so every caller supplies a localized string — a table with no name is
	 * indistinguishable from any other table in a screen reader's table list.
	 */
	ariaLabel: string;
	size?: TableSize;
	/**
	 * Whether the full result set is being (re)fetched — e.g. the initial load, or a
	 * refetch triggered by a filter/sort change. Not meant for incremental pagination
	 * (`onVerticalScrollStartReach`/`onVerticalScrollEndReach`), which already tracks its
	 * own in-flight state and should feel incremental rather than block the whole table.
	 * Renders the design system's built-in skeleton rows when there is no data yet
	 * (initial load), or a dimming overlay over the existing rows otherwise (refetch).
	 */
	isFetching?: boolean;
	/**
	 * Compact initial-load skeleton: renders this many skeleton rows under blank, non-sortable headers
	 * instead of the design system's default rows with live headers.
	 */
	loadingRowCount?: number;
	/**
	 * Whether a previous page is currently being fetched via `onVerticalScrollStartReach`.
	 * The design system renders a single skeleton row above the existing rows.
	 */
	isFetchingPreviousPage?: boolean;
	/** Same as `isFetchingPreviousPage`, for a next page fetched via `onVerticalScrollEndReach`. */
	isFetchingNextPage?: boolean;
	/** Whether a previous page is available to fetch via `onVerticalScrollStartReach`. Defaults to `true`. */
	hasPreviousPage?: boolean;
	/** Same as `hasPreviousPage`, for a next page fetched via `onVerticalScrollEndReach`. */
	hasNextPage?: boolean;
	emptyState?: React.ReactNode;
	hideHeaderWhenEmpty?: boolean;
	/**
	 * Extra classes for the outer wrapper. Use descendant selectors (e.g.
	 * `[&_[data-slot=icon-button]]:size-6`) to restyle the design system's own table parts, which
	 * `DataTable` does not expose. Use `borderless` instead of overriding the container border.
	 */
	className?: string;
	borderless?: boolean;
	defaultSort?: Parameters<typeof useUrlSort>[0]['defaultSort'];
	/** Content shown below a row once its expand toggle is opened; return `null` for rows without details. */
	expansion?: (row: TRow) => React.ReactNode;
	expandRowLabel?: string;
	collapseRowLabel?: string;
	onVerticalScrollStartReach?: () => void;
	onVerticalScrollEndReach?: () => void;
	onRowClick?: (row: TRow) => void;
	'data-testid'?: string;
};

type SelectionProps = {
	selectionType: 'checkbox';
	selectAllLabel: string;
	selectRowLabel: (rowId: string) => string;
	checkIsAllSelected: () => boolean;
	checkIsIndeterminate: () => boolean;
	checkIsRowSelected: (rowId: string) => boolean;
	// Includes selected rows that are not loaded (e.g. evicted pages or "select all")
	selectedCount: number;
	onSelectAll: () => void;
	onSelect: (rowId: string) => void;
	onReset: () => void;
	batchActions?: BatchAction[];
	selectionCountLabel?: React.ReactNode;
	batchActionsLabel?: string;
	batchActionsCancelLabel?: string;
};

type BatchAction = {
	id: string;
	label: string;
	variant?: 'default' | 'destructive';
	icon?: React.ReactNode;
	disabled?: boolean;
	onClick: () => void;
};

type Props<TRow> = BaseProps<TRow> & ({selectionType?: undefined} | SelectionProps);
type DataTableCellRenderer<TRow> = Extract<DataTableColumn<TRow>['cell'], (props: never) => React.ReactNode>;
type DataTableCellContext<TRow> = Parameters<DataTableCellRenderer<TRow>>[0];

function isCellRenderer<TRow>(cell: DataTableColumn<TRow>['cell']): cell is DataTableCellRenderer<TRow> {
	return typeof cell === 'function';
}

function getColumnId<TRow>(column: SortableTableColumn<TRow>) {
	return column.enableSorting === true ? column.id : `col-${column.id}`;
}

// Overrides that depend on DS DataTable internals (`data-slot` hooks). Remove once the DS exposes props.
function getDataTableOverrides({
	isEmpty,
	hasSelectionColumn,
	hasScrollHandlers,
}: {
	isEmpty: boolean;
	hasSelectionColumn: boolean;
	hasScrollHandlers: boolean;
}) {
	return cn(
		hasScrollHandlers && 'h-full',
		'[&_[data-slot=table-row]:has(+[data-slot=data-table-fill-row])]:border-b-0!',
		// data-table > div, table-container, table: stretch the empty state to the panel height;
		// table-header tr: keep the header row at 40px while stretched
		isEmpty &&
			'[&_[data-slot=data-table]]:h-full [&_[data-slot=data-table]>div]:h-full [&_[data-slot=table-container]]:h-full [&_[data-slot=table]]:h-full [&_[data-slot=table-header]_tr]:h-10',
		hasSelectionColumn &&
			cn(
				// data-table-skeleton-row: the DS draws the same wide bar in every column, including the checkbox one
				'[&_[data-slot=data-table-skeleton-row]_td:first-child>div]:w-4 [&_[data-slot=data-table-skeleton-row]_td:first-child>div]:rounded-sm',
				// tbody tr: selection lives outside the DS table, so rows with a checked checkbox get the token the DS
				// uses for `data-state=selected`
				'[&_tbody_tr:has([aria-checked=true])]:bg-[var(--accent-background-subtle)]',
				// skeleton row: the DS selection column renders a checkbox in every row, including loading skeletons
				'[&_[data-slot=data-table-skeleton-row]_[role=checkbox]]:hidden',
			),
	);
}

const DS_TABLE_SIZE: Record<TableSize, 'sm' | 'md' | 'lg'> = {
	xs: 'sm',
	sm: 'sm',
	md: 'md',
	lg: 'lg',
	xl: 'lg',
};

function SortableTable<TRow>(props: Props<TRow>) {
	const {t} = useTranslation();
	const {
		columns,
		rows,
		rowKey,
		ariaLabel,
		size = 'sm',
		isFetching = false,
		loadingRowCount,
		isFetchingPreviousPage = false,
		isFetchingNextPage = false,
		hasPreviousPage = true,
		hasNextPage = true,
		emptyState,
		hideHeaderWhenEmpty = false,
		className,
		borderless,
		defaultSort,
		expansion,
		expandRowLabel,
		collapseRowLabel,
		onVerticalScrollStartReach,
		onVerticalScrollEndReach,
		onRowClick,
		'data-testid': dataTestId,
	} = props;
	const selection = props.selectionType === 'checkbox' ? props : undefined;
	const hasScrollHandlers = onVerticalScrollStartReach !== undefined || onVerticalScrollEndReach !== undefined;

	const hasSelectionColumn = selection !== undefined;

	const isInitialLoad = isFetching && rows.length === 0;
	const isCompactLoad = isInitialLoad && loadingRowCount !== undefined;
	// eslint-disable-next-line react-hooks/refs -- mutated during render to keep wrapper identity stable per column
	const cellById = useRef(new Map<string, DataTableColumn<TRow>['cell']>());
	// eslint-disable-next-line react-hooks/refs -- mutated during render to keep wrapper identity stable per column
	const stableCellById = useRef(new Map<string, DataTableCellRenderer<TRow>>());

	const dataColumns: SortableTableColumn<TRow>[] = useMemo(() => {
		const createStableCell = (columnId: string) => {
			const stableCell = (info: DataTableCellContext<TRow>) => {
				// oxlint-disable-next-line react/refs -- map is a stable cache keyed by column id
				const currentCell = cellById.current.get(columnId);
				return isCellRenderer(currentCell) ? currentCell(info) : (currentCell ?? info.getValue());
			};
			// eslint-disable-next-line react-hooks/refs -- map is a stable cache keyed by column id
			// oxlint-disable-next-line react/refs -- map is a stable cache keyed by column id
			stableCellById.current.set(columnId, stableCell);
			return stableCell;
		};

		const applyTableOverrides = (column: SortableTableColumn<TRow>): SortableTableColumn<TRow> => {
			const columnId = getColumnId(column);
			const sortableColumn =
				column.enableSorting === true && !('accessorFn' in column) && !('accessorKey' in column)
					? {...column, accessorFn: () => null}
					: column;
			const tableColumn = isCompactLoad ? {...sortableColumn, header: '', enableSorting: false} : sortableColumn;
			const sortableHeaderLabel =
				tableColumn.enableSorting === true && typeof tableColumn.header === 'string' && tableColumn.header !== ''
					? tableColumn.header
					: undefined;
			const sortByLabel =
				sortableHeaderLabel === undefined
					? undefined
					: t('operate.shared.sortableTable.sortBy', {label: sortableHeaderLabel});
			// eslint-disable-next-line react-hooks/refs -- map is a stable cache keyed by column id
			// oxlint-disable-next-line react/refs -- map is a stable cache keyed by column id
			cellById.current.set(columnId, column.cell);
			// oxlint-disable-next-line react/refs -- map is a stable cache keyed by column id
			const stableCell = stableCellById.current.get(columnId) ?? createStableCell(columnId);

			return {
				...tableColumn,
				id: columnId,
				header:
					sortByLabel === undefined
						? tableColumn.header
						: () => (
								<Tooltip>
									<TooltipTrigger asChild>
										<span className="inline-flex" title={sortByLabel}>
											<span className="sr-only">{sortByLabel}</span>
											<span aria-hidden>{sortableHeaderLabel}</span>
										</span>
									</TooltipTrigger>
									<TooltipContent>{sortByLabel}</TooltipContent>
								</Tooltip>
							),
				cell: stableCell,
			};
		};

		// oxlint-disable-next-line react/refs -- map refs are intentionally read/written while deriving stable cells
		return columns.map(applyTableOverrides);
	}, [columns, isCompactLoad, t]);
	const {hasSortableColumns, sortState, handleSortingChange} = useUrlSort({columns: dataColumns, defaultSort});

	const loadedRowIds = useMemo(() => rows.map(rowKey), [rows, rowKey]);
	const checkIsRowSelected = selection?.checkIsRowSelected;
	const selectedRowIds = useMemo(() => {
		if (checkIsRowSelected === undefined) {
			return undefined;
		}
		return Object.fromEntries(loadedRowIds.filter(checkIsRowSelected).map((id) => [id, true]));
	}, [loadedRowIds, checkIsRowSelected]);

	// The DS reports a full next selection without saying which control changed it, so remember what was clicked
	const lastCheckboxClickRef = useRef<'header' | 'row' | null>(null);
	const trackCheckboxClick = (event: React.MouseEvent) => {
		const checkbox = (event.target as Element).closest('[role=checkbox]');
		if (checkbox === null) {
			lastCheckboxClickRef.current = null;
			return;
		}
		lastCheckboxClickRef.current = checkbox.closest('[data-slot=table-header]') === null ? 'row' : 'header';
	};

	// The DS reports a full next selection; translate it into the callbacks of the selection model
	const handleSelectedRowsChange = (next: Record<string, boolean>) => {
		if (selection === undefined || selectedRowIds === undefined) {
			return;
		}
		const nextIds = loadedRowIds.filter((id) => next[id]);
		const changedIds = loadedRowIds.filter((id) => (next[id] ?? false) !== (selectedRowIds[id] ?? false));
		const [onlyChangedId] = changedIds;

		if (lastCheckboxClickRef.current === 'row' && changedIds.length === 1 && onlyChangedId !== undefined) {
			selection.onSelect(onlyChangedId);
			return;
		}

		if (lastCheckboxClickRef.current === 'header' && selection.checkIsAllSelected()) {
			selection.onReset();
			return;
		}

		// A fully selected loaded window with matches outside it shows a partial header, which selects everything
		const isPartialHeaderClick = lastCheckboxClickRef.current === 'header' && !selection.checkIsAllSelected();

		if (nextIds.length === 0 && !isPartialHeaderClick) {
			// Also what the batch bar's cancel button reports, so it must clear rows that are not loaded too
			selection.onReset();
		} else if (!selection.checkIsAllSelected()) {
			// `onSelectAll` toggles: from a partial selection the first call clears it, the second selects everything
			if (selection.checkIsIndeterminate()) {
				selection.onSelectAll();
			}
			selection.onSelectAll();
		}
	};

	const batchActions = selection?.batchActions;

	// The DS shows the batch bar from the resolved rows, so pad with placeholders for selected rows that are not loaded
	const getSelectedRows = () => {
		if (selection === undefined) {
			return [];
		}
		const loadedSelected = rows.filter((row) => selection.checkIsRowSelected(rowKey(row)));
		const missingCount = Math.max(selection.selectedCount - loadedSelected.length, 0);
		// Only the length matters for the batch bar; extending it leaves holes instead of allocating one entry per
		// unloaded selected row, which can be the whole result set
		loadedSelected.length += missingCount;
		return loadedSelected;
	};

	const tableRootRef = useRef<HTMLDivElement | null>(null);

	// The DS derives the header checkbox from the loaded rows only, so a window that is fully selected looks like
	// "all selected" even when matches outside it are not. Show it as partial until the whole result set is selected.
	useLayoutEffect(() => {
		if (selection === undefined || loadedRowIds.length === 0) {
			return;
		}
		const headerCheckbox = tableRootRef.current?.querySelector('[data-slot=table-header] [role=checkbox]');
		const allLoadedSelected = loadedRowIds.every(selection.checkIsRowSelected);
		if (headerCheckbox && allLoadedSelected) {
			// The DS prop does not change between the two states, so React never rewrites what was patched before
			const isPartial = !selection.checkIsAllSelected();
			headerCheckbox.setAttribute('aria-checked', isPartial ? 'mixed' : 'true');
			headerCheckbox.setAttribute('data-state', isPartial ? 'indeterminate' : 'checked');
		}
	});

	if (rows.length === 0 && emptyState !== undefined && hideHeaderWhenEmpty) {
		return (
			<div
				className={cn('flex h-full items-center justify-center', hasScrollHandlers && 'flex-1 overflow-y-auto')}
				data-testid={dataTestId}
			>
				{emptyState}
			</div>
		);
	}

	return (
		<div className={cn('relative', hasScrollHandlers && 'h-full min-h-0 flex-1', className)}>
			{isFetching && !isInitialLoad && (
				<div
					aria-hidden
					className="pointer-events-none absolute inset-0 z-20 bg-neutral-background-subtle opacity-50"
					data-testid={dataTestId !== undefined ? `${dataTestId}-loading-overlay` : undefined}
				/>
			)}
			<div
				ref={tableRootRef}
				onClickCapture={hasSelectionColumn ? trackCheckboxClick : undefined}
				className={cn(getDataTableOverrides({isEmpty: rows.length === 0, hasSelectionColumn, hasScrollHandlers}))}
				data-testid={dataTestId}
			>
				{/* oxlint-disable-next-line camunda-ds/prefer-link-props -- row click selects the row, it does not navigate */}
				<DataTable<TRow>
					columns={dataColumns}
					data={rows}
					getRowId={rowKey}
					borderless={borderless}
					fillHeight={hasScrollHandlers || rows.length === 0}
					aria-label={ariaLabel}
					size={DS_TABLE_SIZE[size]}
					emptyState={emptyState}
					loading={isInitialLoad}
					loadingRowCount={isCompactLoad ? loadingRowCount : undefined}
					infiniteScroll={
						hasScrollHandlers
							? {
									root: 'self',
									hasPreviousPage: onVerticalScrollStartReach !== undefined && hasPreviousPage,
									hasNextPage: onVerticalScrollEndReach !== undefined && hasNextPage,
									isFetchingPreviousPage,
									isFetchingNextPage,
									onLoadPrevious: onVerticalScrollStartReach,
									onLoadNext: onVerticalScrollEndReach,
								}
							: undefined
					}
					rowSelection={
						selectedRowIds === undefined ? undefined : {selectedRowIds, onSelectedRowsChange: handleSelectedRowsChange}
					}
					selectAllRowsLabel={selection?.selectAllLabel}
					getRowSelectionLabel={selection === undefined ? undefined : (row) => selection.selectRowLabel(rowKey(row))}
					batchActions={batchActions}
					batchActionsLabel={selection?.batchActionsLabel}
					batchActionsCancelLabel={selection?.batchActionsCancelLabel}
					selectionCountLabel={selection?.selectionCountLabel}
					getSelectedRows={selection === undefined ? undefined : getSelectedRows}
					onRowClick={onRowClick}
					expansion={expansion}
					getRowCanExpand={expansion === undefined ? undefined : (row) => expansion(row) != null}
					expandRowLabel={expandRowLabel}
					collapseRowLabel={collapseRowLabel}
					sorting={
						hasSortableColumns && !isCompactLoad
							? {manual: true, sortState, onSortingChange: handleSortingChange}
							: undefined
					}
				/>
			</div>
		</div>
	);
}

export {SortableTable};
