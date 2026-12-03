/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo} from 'react';
import {useNavigate, useSearch} from '@tanstack/react-router';
import {z} from 'zod';
import type {QuerySortOrder} from '@camunda/camunda-api-zod-schemas/8.11';
import type {DataTableColumn, SortingConfig} from '@camunda/design-system';
import {createSortSearchParamSchema} from '#/shared/sortSearchParam';
import {getColumnKey} from './getColumnKey';

type SortingState = NonNullable<SortingConfig['sortState']>;

type DefaultSort = {
	field: string;
	order?: QuerySortOrder;
};

type UseUrlSortParams<TRow> = {
	columns: DataTableColumn<TRow>[];
	defaultSort?: DefaultSort;
	onSort?: (sortKey: string, order: QuerySortOrder) => void;
};

const sortSearchParamSchema = createSortSearchParamSchema(z.string());

function getColumnSortKey<TRow>(column: DataTableColumn<TRow>) {
	return column.enableSorting === true ? getColumnKey(column) : undefined;
}

function useUrlSort<TRow>({columns, defaultSort, onSort}: UseUrlSortParams<TRow>) {
	const navigate = useNavigate();
	const sort = useSearch({
		strict: false,
		select: (search) => (typeof search.sort === 'string' ? search.sort : undefined),
	});

	const sortableColumns = useMemo(
		() => new Set(columns.map(getColumnSortKey).filter((sortKey) => sortKey !== undefined)),
		[columns],
	);

	const hasSortableColumns = sortableColumns.size > 0;
	const {field: currentSortField, order: currentSortOrder} = useMemo(
		() => sortSearchParamSchema.safeParse(sort).data ?? {field: '', order: undefined},
		[sort],
	);
	const hasSortInUrl = currentSortField !== '';
	const activeSortField =
		(hasSortInUrl && sortableColumns.has(currentSortField) ? currentSortField : undefined) ??
		(!hasSortInUrl && defaultSort && sortableColumns.has(defaultSort.field) ? defaultSort.field : undefined);
	const defaultSortOrder = defaultSort?.field === activeSortField ? defaultSort?.order : undefined;
	const activeOrder: QuerySortOrder =
		(currentSortField === activeSortField ? currentSortOrder : undefined) ?? defaultSortOrder ?? 'DESC';
	const sortState: SortingState =
		activeSortField === undefined ? [] : [{id: activeSortField, desc: activeOrder === 'DESC'}];

	const handleSortingChange = (next: SortingState) => {
		const nextSort = next[0];
		if (nextSort !== undefined && nextSort.id === activeSortField && nextSort.desc === (activeOrder === 'DESC')) {
			return;
		}

		const clickedSortField = nextSort?.id ?? sortState[0]?.id;
		if (clickedSortField === undefined || !sortableColumns.has(clickedSortField)) {
			return;
		}

		const defaultOrder = (clickedSortField === defaultSort?.field ? defaultSort.order : undefined) ?? 'DESC';
		const isActive = clickedSortField === activeSortField;
		const order: QuerySortOrder = isActive ? (activeOrder === 'ASC' ? 'DESC' : 'ASC') : defaultOrder;

		onSort?.(clickedSortField, order);
		void navigate({to: '.', search: (prev) => ({...prev, sort: `${clickedSortField}+${order}`})});
	};

	return {
		hasSortableColumns,
		sortState,
		handleSortingChange,
	};
}

export {useUrlSort};
export type {DefaultSort};
