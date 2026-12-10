/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId, useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {
	Table,
	TableBody,
	TableCell,
	TableContainer,
	TableExpandedRow,
	TableExpandRow,
	TableHead,
	TableHeader,
	TableRow,
} from '@carbon/react';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {getVariableOperationLabel} from './getVariableOperationLabel';
import {VariableHistoryValue} from './VariableHistoryValue';
import {VariableHistoryError} from './VariableHistoryError';
import {ScrollContainer, SecondaryLine, TwoLines, ValueCellPreview} from './variableHistory.styled';

type Props = {
	variableName: string;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	sortLabel: string;
	resolveElementName: (elementId: string) => string;
	onSort: () => void;
	onVerticalScrollEndReach: () => void;
};

function HistoryRow({
	item,
	resolveElementName,
	expandHeader,
}: {
	item: VariableHistoryItem;
	resolveElementName: Props['resolveElementName'];
	expandHeader: string;
}) {
	const {t} = useTranslation();
	const [isExpanded, setIsExpanded] = useState(false);
	const detailId = useId();
	const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});
	const [date, time] = formatTimestamp(item.timestamp).split(' ');
	return (
		<>
			<TableExpandRow
				expandHeader={expandHeader}
				isExpanded={isExpanded}
				aria-controls={isExpanded ? detailId : undefined}
				aria-label={t(
					isExpanded
						? 'operate.processInstance.variableHistory.hideFullValue'
						: 'operate.processInstance.variableHistory.showFullValue',
				)}
				onExpand={() => setIsExpanded((expanded) => !expanded)}
			>
				<TableCell>{item.elementId ?? '—'}</TableCell>
				<TableCell>
					<TwoLines>
						<span>{actor.name}</span>
						{actor.typeLabel !== actor.name && <SecondaryLine>{actor.typeLabel}</SecondaryLine>}
					</TwoLines>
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
					<VariableHistoryValue item={item} errorAlert={VariableHistoryError} />
				</TableExpandedRow>
			)}
		</>
	);
}

const VariableHistoryTable: React.FC<Props> = ({
	variableName,
	items,
	order,
	sortLabel,
	resolveElementName,
	onSort,
	onVerticalScrollEndReach,
}) => {
	const {t} = useTranslation();
	const scrollableContainerRef = useRef<HTMLDivElement | null>(null);
	const expandHeaderId = useId();

	return (
		<ScrollContainer ref={scrollableContainerRef}>
			<TableContainer>
				<Table
					size="sm"
					isSortable
					aria-label={t('operate.processInstance.variableHistory.list', {name: variableName})}
				>
					<TableHead>
						<TableRow>
							<TableHeader id={expandHeaderId}>
								<span className="cds--visually-hidden">
									{t('operate.processInstance.variableHistory.showFullValue')}
								</span>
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
							{items.map((item) => (
								<HistoryRow
									key={item.variableHistoryItemKey}
									item={item}
									resolveElementName={resolveElementName}
									expandHeader={expandHeaderId}
								/>
							))}
						</TableBody>
					</InfiniteScroller>
				</Table>
			</TableContainer>
		</ScrollContainer>
	);
};

export {VariableHistoryTable};
