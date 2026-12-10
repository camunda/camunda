/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useMemo} from 'react';
import {useTranslation} from 'react-i18next';
import {Alert, Button, DataTable, EmptyState, type DataTableColumn} from '@camunda/design-system';
import {History} from '@camunda/design-system/icons';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from '../getVariableHistoryActor';
import {getVariableOperationLabel} from '../getVariableOperationLabel';
import {getVariableHistoryElementId} from '../getVariableHistoryElementId';
import {VariableHistoryEntryDetails} from './VariableHistoryEntryDetails';
import {VariableHistoryElement} from './VariableHistoryElement';

type Props = {
	variableName: string;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	nextPageCursor: string | null;
	isPlaceholderData: boolean;
	hasElementFilter: boolean;
	sortLabel: string;
	gapReason: string | null;
	isLoading: boolean;
	hasNextPage: boolean;
	isFetchingNextPage: boolean;
	filterLabel: string | null;
	businessObjects?: BusinessObjects;
	resolveElementName: (elementId: string) => string;
	onRemoveFilter: () => void;
	onSort: () => void;
	onLoadNext: () => void;
};

type HistoryEntryRow = {kind: 'entry'; item: VariableHistoryItem};
type GapMarkerRow = {kind: 'gap-marker'; rowId: string; gapReason: string};
type HistoryRow = HistoryEntryRow | GapMarkerRow;

const VariableHistoryTable: React.FC<Props> = ({
	variableName,
	items,
	order,
	nextPageCursor,
	isPlaceholderData,
	hasElementFilter,
	sortLabel,
	gapReason,
	isLoading,
	hasNextPage,
	isFetchingNextPage,
	filterLabel,
	businessObjects,
	resolveElementName,
	onRemoveFilter,
	onSort,
	onLoadNext,
}) => {
	const {t} = useTranslation();
	const rows = useMemo<HistoryRow[]>(() => {
		const entryRows = items.map((item) => ({kind: 'entry', item}) satisfies HistoryEntryRow);

		if (gapReason === null) {
			return entryRows;
		}

		const marker = {kind: 'gap-marker', rowId: `gap-marker-${order}`, gapReason} satisfies GapMarkerRow;

		return order === 'ASC' ? [marker, ...entryRows] : [...entryRows, marker];
	}, [items, order, gapReason]);

	const columns: DataTableColumn<HistoryRow>[] = useMemo(
		() => [
			{
				id: 'element',
				header: t('operate.processInstance.variableHistory.columns.element'),
				cell: ({row}) =>
					row.original.kind === 'entry' ? (
						<VariableHistoryElement
							elementId={getVariableHistoryElementId(row.original.item)}
							elementInstanceKey={row.original.item.elementInstanceKey}
							businessObjects={businessObjects}
						/>
					) : (
						<Alert
							variant="info"
							title={t('operate.processInstance.variableHistory.gapHeading')}
							description={row.original.gapReason}
						/>
					),
			},
			{
				id: 'actor',
				header: t('operate.processInstance.variableHistory.columns.actor'),
				cell: ({row}) => {
					if (row.original.kind !== 'entry') {
						return null;
					}

					const actor = getVariableHistoryActor(row.original.item, {t, getElementName: resolveElementName});
					return (
						<span className="flex flex-col text-sm">
							<span className="wrap-anywhere">{actor.name}</span>
							{actor.typeLabel !== actor.name && (
								<span className="text-xs text-neutral-foreground-subtle">{actor.typeLabel}</span>
							)}
						</span>
					);
				},
			},
			{
				id: 'operation',
				header: t('operate.processInstance.variableHistory.columns.operation'),
				cell: ({row}) => (
					<span className="text-sm">
						{row.original.kind === 'entry'
							? getVariableOperationLabel(t, row.original.item.variableOperationType)
							: null}
					</span>
				),
			},
			{
				id: 'value',
				header: t('operate.processInstance.variableHistory.columns.value'),
				cell: ({row}) => (
					<div className="min-w-36">
						<span className="line-clamp-3 w-0 min-w-full font-mono text-xs wrap-anywhere">
							{row.original.kind === 'entry' ? row.original.item.value : null}
						</span>
					</div>
				),
			},
			{
				id: 'time',
				accessorFn: () => null,
				header: () => (
					<>
						<span aria-hidden>{t('operate.processInstance.variableHistory.columns.time')}</span>
						<span className="sr-only">{sortLabel}</span>
					</>
				),
				cell: ({row}) => {
					if (row.original.kind !== 'entry') {
						return null;
					}

					const [date, time] = formatTimestamp(row.original.item.timestamp).split(' ');
					return (
						<span className="flex flex-col text-sm whitespace-nowrap">
							<span>{date}</span>
							<span className="text-xs text-neutral-foreground-subtle">{time}</span>
						</span>
					);
				},
			},
		],
		[t, sortLabel, businessObjects, resolveElementName],
	);
	const expansion = useCallback(
		(row: HistoryRow) =>
			row.kind !== 'entry' ? null : (
				<VariableHistoryEntryDetails
					item={row.item}
					items={items}
					order={order}
					nextPageCursor={nextPageCursor}
					isPlaceholderData={isPlaceholderData}
					hasElementFilter={hasElementFilter}
					resolveElementName={resolveElementName}
				/>
			),
		[items, order, nextPageCursor, isPlaceholderData, hasElementFilter, resolveElementName],
	);

	return (
		<div className="flex h-full min-h-0 flex-col">
			<DataTable<HistoryRow>
				columns={columns}
				data={rows}
				getRowId={(row) => (row.kind === 'entry' ? row.item.variableHistoryItemKey : row.rowId)}
				expansion={expansion}
				getRowCanExpand={(row) => row.kind === 'entry'}
				expandRowLabel={t('operate.processInstance.variableHistory.expandRow')}
				collapseRowLabel={t('operate.processInstance.variableHistory.collapseRow')}
				aria-label={t('operate.processInstance.variableHistory.list', {name: variableName})}
				size="sm"
				borderless
				fillHeight={items.length === 0}
				loading={isLoading}
				sorting={{manual: true, sortState: [{id: 'time', desc: order === 'DESC'}], onSortingChange: onSort}}
				infiniteScroll={{root: 'self', hasNextPage, isFetchingNextPage, onLoadNext}}
				emptyState={
					filterLabel === null ? (
						<EmptyState
							size="sm"
							headingLevel={4}
							icon={<History aria-hidden />}
							heading={t('operate.processInstance.variableHistory.emptyHeading')}
							description={t('operate.processInstance.variableHistory.emptyDescription')}
						/>
					) : (
						<EmptyState
							size="sm"
							headingLevel={4}
							icon={<History aria-hidden />}
							heading={t('operate.processInstance.variableHistory.emptyFiltered', {element: filterLabel})}
							action={
								<Button variant="secondary" size="sm" onClick={onRemoveFilter}>
									{t('operate.processInstance.variableHistory.removeFilter')}
								</Button>
							}
						/>
					)
				}
			/>
		</div>
	);
};

export {VariableHistoryTable};
