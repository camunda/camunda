/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {Table, TableBody, TableCell, TableContainer, TableHead, TableHeader, TableRow} from '@carbon/react';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {getVariableOperationLabel} from './getVariableOperationLabel';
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
								return (
									<TableRow key={item.variableHistoryItemKey}>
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
									</TableRow>
								);
							})}
						</TableBody>
					</InfiniteScroller>
				</Table>
			</TableContainer>
		</ScrollContainer>
	);
};

export {VariableHistoryTable};
