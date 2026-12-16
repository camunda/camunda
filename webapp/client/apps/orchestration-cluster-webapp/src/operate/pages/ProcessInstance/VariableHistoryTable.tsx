/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Fragment, useId, useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {
	InlineNotification,
	Table,
	TableBody,
	TableCell,
	TableContainer,
	TableExpandRow,
	TableExpandedRow,
	TableHead,
	TableHeader,
	TableRow,
} from '@carbon/react';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {getVariableOperationLabel} from './getVariableOperationLabel';
import {useVariableHistoryViewState} from './useVariableHistoryViewState';
import {VariableHistoryEntryDetails} from './VariableHistoryEntryDetails';
import {getVariableHistoryElementId} from './getVariableHistoryElementId';
import {VariableHistoryElement} from './VariableHistoryElement';
import {
	ActorLines,
	GapMarker,
	ScrollContainer,
	SecondaryLine,
	TwoLines,
	ValueCellPreview,
} from './variableHistory.styled';

type Props = {
	variableKey: string;
	variableName: string;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	nextPageCursor: string | null;
	isPlaceholderData: boolean;
	hasElementFilter: boolean;
	sortLabel: string;
	businessObjects?: BusinessObjects;
	hasGap: boolean;
	gapReason: string | null;
	previousValueLabel: string;
	forbiddenInfo: string;
	resolveElementName: (elementId: string) => string;
	onSort: () => void;
	onVerticalScrollEndReach: () => void;
};

const VariableHistoryTable: React.FC<Props> = ({
	variableKey,
	variableName,
	items,
	order,
	nextPageCursor,
	isPlaceholderData,
	hasElementFilter,
	sortLabel,
	businessObjects,
	hasGap,
	gapReason,
	previousValueLabel,
	forbiddenInfo,
	resolveElementName,
	onSort,
	onVerticalScrollEndReach,
}) => {
	const {t} = useTranslation();
	const scrollableContainerRef = useRef<HTMLDivElement | null>(null);
	const expandHeaderId = useId();
	const [userExpandedRowKey, setUserExpandedRowKey] = useState<string | null>(null);
	const {expandedRowKeys, setRowExpanded, saveScrollTop} = useVariableHistoryViewState({
		variableKey,
		listKey: order,
		scrollContainerRef: scrollableContainerRef,
	});
	const gapMarker = hasGap ? (
		<GapMarker>
			<InlineNotification
				kind="info"
				lowContrast
				hideCloseButton
				title={t('operate.processInstance.variableHistory.gapHeading')}
				subtitle={gapReason ?? undefined}
			/>
		</GapMarker>
	) : null;

	return (
		<ScrollContainer ref={scrollableContainerRef} onScroll={(event) => saveScrollTop(event.currentTarget.scrollTop)}>
			{order === 'ASC' && gapMarker}
			<TableContainer>
				<Table
					size="sm"
					isSortable
					aria-label={t('operate.processInstance.variableHistory.list', {name: variableName})}
				>
					<TableHead>
						<TableRow>
							<TableHeader id={expandHeaderId}>
								<span className="cds--visually-hidden">{t('operate.processInstance.variableHistory.expandRow')}</span>
							</TableHeader>
							<TableHeader>{t('operate.processInstance.variableHistory.columns.element')}</TableHeader>
							<TableHeader>{t('operate.processInstance.variableHistory.columns.actor')}</TableHeader>
							<TableHeader>{t('operate.processInstance.variableHistory.columns.operation')}</TableHeader>
							<TableHeader>{t('operate.processInstance.variableHistory.columns.value')}</TableHeader>
							<TableHeader isSortable isSortHeader sortDirection={order} aria-label={sortLabel} onClick={onSort}>
								{t('operate.processInstance.variableHistory.columns.time')}
							</TableHeader>
						</TableRow>
					</TableHead>
					<InfiniteScroller
						onVerticalScrollEndReach={onVerticalScrollEndReach}
						scrollableContainerRef={scrollableContainerRef}
					>
						<TableBody>
							{items.map((item) => {
								const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});
								const [date, time] = formatTimestamp(item.timestamp).split(' ');
								const isExpanded = expandedRowKeys.includes(item.variableHistoryItemKey);
								const detailId = `variable-history-entry-${item.variableHistoryItemKey}`;
								const expandLabel = t(
									isExpanded
										? 'operate.processInstance.variableHistory.collapseRow'
										: 'operate.processInstance.variableHistory.expandRow',
								);
								return (
									<Fragment key={item.variableHistoryItemKey}>
										<TableExpandRow
											expandHeader={expandHeaderId}
											isExpanded={isExpanded}
											onExpand={() => {
												setUserExpandedRowKey(isExpanded ? null : item.variableHistoryItemKey);
												setRowExpanded(item.variableHistoryItemKey, !isExpanded);
											}}
											aria-controls={isExpanded ? detailId : undefined}
											aria-label={expandLabel}
											expandIconDescription={expandLabel}
										>
											<TableCell>
												<VariableHistoryElement
													elementId={getVariableHistoryElementId(item)}
													elementInstanceKey={item.elementInstanceKey}
													businessObjects={businessObjects}
												/>
											</TableCell>
											<TableCell>
												<ActorLines>
													<span>{actor.name}</span>
													{actor.typeLabel !== actor.name && <SecondaryLine>{actor.typeLabel}</SecondaryLine>}
												</ActorLines>
											</TableCell>
											<TableCell>{getVariableOperationLabel(t, item.variableOperationType)}</TableCell>
											<TableCell>
												<ValueCellPreview>{item.value}</ValueCellPreview>
											</TableCell>
											<TableCell>
												<TwoLines>
													<span>{date}</span>
													<SecondaryLine>{time}</SecondaryLine>
												</TwoLines>
											</TableCell>
										</TableExpandRow>
										{isExpanded && (
											<TableExpandedRow id={detailId} colSpan={6}>
												<VariableHistoryEntryDetails
													item={item}
													items={items}
													order={order}
													nextPageCursor={nextPageCursor}
													isPlaceholderData={isPlaceholderData}
													hasElementFilter={hasElementFilter}
													previousValueLabel={previousValueLabel}
													forbiddenInfo={forbiddenInfo}
													shouldScrollIntoView={userExpandedRowKey === item.variableHistoryItemKey}
													resolveElementName={resolveElementName}
												/>
											</TableExpandedRow>
										)}
									</Fragment>
								);
							})}
						</TableBody>
					</InfiniteScroller>
				</Table>
			</TableContainer>
			{order === 'DESC' && gapMarker}
		</ScrollContainer>
	);
};

export {VariableHistoryTable};
