/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Fragment, useLayoutEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {
	DataTable,
	InlineNotification,
	Table,
	TableBody,
	TableCell,
	TableContainer,
	TableExpandHeader,
	TableExpandRow,
	TableExpandedRow,
	TableHead,
	TableHeader,
	TableRow,
} from '@carbon/react';
import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {ColumnHeader} from '#/operate/shared/SortableTable/ColumnHeader';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {getVariableOperationLabel} from './getVariableOperationLabel';
import {getVariableHistoryRowLabel} from './getVariableHistoryRowLabel';
import {isValueUnavailable} from './isValueUnavailable';
import {useVariableHistoryViewState} from './useVariableHistoryViewState';
import {VariableHistoryStep} from './VariableHistoryStep';
import {VariableHistoryEntryDetails} from './VariableHistoryEntryDetails';
import {
	GapMarker,
	IdentifierText,
	ScrollContainer,
	SecondaryLine,
	TwoLines,
	ValueCellPreview,
} from './variableHistory.styled';

type Props = {
	variableKey: string;
	listKey: string;
	variableName: string;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	hasGap: boolean;
	unrecordedSourcesMessage: string | null;
	businessObjects?: BusinessObjects;
	resolveElementName: (elementId: string) => string;
	onVerticalScrollEndReach: () => void;
};

const VariableHistoryTable: React.FC<Props> = ({
	variableKey,
	listKey,
	variableName,
	items,
	order,
	hasGap,
	unrecordedSourcesMessage,
	businessObjects,
	resolveElementName,
	onVerticalScrollEndReach,
}) => {
	const {t} = useTranslation();
	const scrollableContainerRef = useRef<HTMLDivElement | null>(null);
	const {expandedRowKeys, setRowExpanded, initialScrollTop, saveScrollTop} = useVariableHistoryViewState(
		variableKey,
		listKey,
	);

	useLayoutEffect(() => {
		scrollableContainerRef.current?.scrollTo({top: initialScrollTop});
	}, [initialScrollTop]);

	const headers = [
		{key: 'element', header: t('operate.processInstance.variableHistory.columns.element')},
		{key: 'actor', header: t('operate.processInstance.variableHistory.columns.actor')},
		{key: 'operation', header: t('operate.processInstance.variableHistory.columns.operation')},
		{key: 'value', header: t('operate.processInstance.variableHistory.columns.value')},
		{key: 'time', header: t('operate.processInstance.variableHistory.columns.time'), sortKey: 'variableHistoryItemKey'},
	];
	const itemsByKey = new Map(items.map((item) => [item.variableHistoryItemKey, item]));
	const rows = items.map((item) => {
		const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});
		const valueUnavailable = isValueUnavailable(item.value);
		const [date, time] = formatTimestamp(item.timestamp).split(' ');
		return {
			id: item.variableHistoryItemKey,
			element: (
				<VariableHistoryStep
					elementId={item.elementId}
					elementInstanceKey={item.elementInstanceKey}
					businessObjects={businessObjects}
					resolveElementName={resolveElementName}
				/>
			),
			actor: (
				<TwoLines>
					{[item.actorId, item.agentElementId].includes(actor.name) ? (
						<IdentifierText>{actor.name}</IdentifierText>
					) : (
						<span>{actor.name}</span>
					)}
					{actor.typeLabel !== actor.name && <SecondaryLine>{actor.typeLabel}</SecondaryLine>}
				</TwoLines>
			),
			operation: getVariableOperationLabel(t, item.variableOperationType),
			value: (
				<ValueCellPreview $isUnavailable={valueUnavailable}>
					{valueUnavailable ? t('operate.processInstance.variableHistory.valueUnavailable') : item.value}
				</ValueCellPreview>
			),
			time: (
				<TwoLines>
					<span>{date}</span>
					<SecondaryLine>{time}</SecondaryLine>
				</TwoLines>
			),
		};
	});
	const gapMarker = hasGap ? (
		<GapMarker>
			<InlineNotification
				kind="info"
				lowContrast
				hideCloseButton
				title={t('operate.processInstance.variableHistory.gapHeading')}
				subtitle={unrecordedSourcesMessage ?? undefined}
			/>
		</GapMarker>
	) : null;

	return (
		<ScrollContainer ref={scrollableContainerRef} onScroll={(event) => saveScrollTop(event.currentTarget.scrollTop)}>
			{order === 'ASC' && gapMarker}
			<DataTable rows={rows} headers={headers} size="sm">
				{({rows, getTableProps, getRowProps, getExpandHeaderProps}) => (
					<TableContainer>
						<Table
							{...getTableProps()}
							isSortable
							aria-label={t('operate.processInstance.variableHistory.list', {name: variableName})}
						>
							<TableHead>
								<TableRow>
									<TableExpandHeader
										{...getExpandHeaderProps()}
										aria-label={t('operate.processInstance.variableHistory.expandRow')}
									/>
									{headers.map(({key, header, sortKey}) =>
										sortKey === undefined ? (
											<TableHeader key={key} isSortable={false}>
												{header}
											</TableHeader>
										) : (
											<ColumnHeader key={key} sortKey={sortKey} label={header} isDefault defaultOrder="DESC" />
										),
									)}
								</TableRow>
							</TableHead>
							<InfiniteScroller
								onVerticalScrollEndReach={onVerticalScrollEndReach}
								scrollableContainerRef={scrollableContainerRef}
							>
								<TableBody>
									{rows.map((row) => {
										const item = itemsByKey.get(row.id);
										if (item === undefined) {
											return null;
										}
										const {key, ...rowProps} = getRowProps({row});
										const isExpanded = expandedRowKeys.includes(row.id);
										const label = getVariableHistoryRowLabel(item, isExpanded, {
											t,
											getElementName: resolveElementName,
										});
										return (
											<Fragment key={key}>
												<TableExpandRow
													{...rowProps}
													isExpanded={isExpanded}
													onExpand={() => setRowExpanded(row.id, !isExpanded)}
													aria-label={label}
													expandIconDescription={label}
												>
													{row.cells.map((cell) => (
														<TableCell key={cell.id} data-column-key={cell.info.header}>
															{cell.value}
														</TableCell>
													))}
												</TableExpandRow>
												{isExpanded && (
													<TableExpandedRow colSpan={headers.length + 1}>
														<VariableHistoryEntryDetails item={item} resolveElementName={resolveElementName} />
													</TableExpandedRow>
												)}
											</Fragment>
										);
									})}
								</TableBody>
							</InfiniteScroller>
						</Table>
					</TableContainer>
				)}
			</DataTable>
			{order === 'DESC' && gapMarker}
		</ScrollContainer>
	);
};

export {VariableHistoryTable};
