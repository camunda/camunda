/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo} from 'react';
import {useTranslation} from 'react-i18next';
import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {Alert} from '@camunda/design-system';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {SortableTable} from '#/operate/shared/SortableTable/shadcn.components/SortableTable';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from '../getVariableHistoryActor';
import {getVariableOperationLabel} from '../getVariableOperationLabel';
import {isValueUnavailable} from '../isValueUnavailable';
import {VariableHistoryStep} from './VariableHistoryStep';
import {VariableHistoryEntryDetails} from './VariableHistoryEntryDetails';

type Props = {
	variableName: string;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	hasGap: boolean;
	unrecordedSourcesMessage: string | null;
	businessObjects?: BusinessObjects;
	resolveElementName: (elementId: string) => string;
	hasNextPage: boolean;
	isFetchingNextPage: boolean;
	onVerticalScrollEndReach: () => void;
};

const VariableHistoryTable: React.FC<Props> = ({
	variableName,
	items,
	order,
	hasGap,
	unrecordedSourcesMessage,
	businessObjects,
	resolveElementName,
	hasNextPage,
	isFetchingNextPage,
	onVerticalScrollEndReach,
}) => {
	const {t} = useTranslation();
	const columns = useMemo(
		() => [
			{
				key: 'step',
				label: t('operate.processInstance.variableHistory.columns.step'),
				render: (item: VariableHistoryItem) => (
					<VariableHistoryStep
						elementId={item.elementId}
						elementInstanceKey={item.elementInstanceKey}
						businessObjects={businessObjects}
						resolveElementName={resolveElementName}
					/>
				),
			},
			{
				key: 'actor',
				label: t('operate.processInstance.variableHistory.columns.actor'),
				render: (item: VariableHistoryItem) => {
					const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});
					return (
						<span className="flex flex-col text-sm">
							<span className="break-words">{actor.name}</span>
							{actor.typeLabel !== actor.name && (
								<span className="text-xs text-neutral-foreground-subtle">{actor.typeLabel}</span>
							)}
						</span>
					);
				},
			},
			{
				key: 'how',
				label: t('operate.processInstance.variableHistory.columns.how'),
				render: (item: VariableHistoryItem) => (
					<span className="text-sm">{getVariableOperationLabel(t, item.variableOperationType)}</span>
				),
			},
			{
				key: 'value',
				label: t('operate.processInstance.variableHistory.columns.value'),
				className: 'min-w-16',
				render: (item: VariableHistoryItem) =>
					isValueUnavailable(item.value) ? (
						<span className="block w-0 min-w-full truncate text-sm text-neutral-foreground-subtle italic">
							{t('operate.processInstance.variableHistory.valueUnavailable')}
						</span>
					) : (
						<span className="block w-0 min-w-full truncate font-mono text-xs">{item.value}</span>
					),
			},
			{
				key: 'time',
				label: t('operate.processInstance.variableHistory.columns.time'),
				sortKey: 'variableHistoryItemKey',
				isDefault: true,
				defaultOrder: 'DESC' as const,
				className: 'whitespace-nowrap',
				render: (item: VariableHistoryItem) => {
					const [date, time] = formatTimestamp(item.timestamp).split(' ');
					return (
						<span className="flex flex-col text-sm">
							<span>{date}</span>
							<span className="text-xs text-neutral-foreground-subtle">{time}</span>
						</span>
					);
				},
			},
		],
		[t, businessObjects, resolveElementName],
	);
	const gapMarker = hasGap ? (
		<div className="px-4 py-2">
			<Alert
				variant="info"
				title={t('operate.processInstance.variableHistory.gapHeading')}
				description={unrecordedSourcesMessage ?? undefined}
			/>
		</div>
	) : null;

	return (
		<SortableTable
			ariaLabel={t('operate.processInstance.variableHistory.list', {name: variableName})}
			size="sm"
			borderless
			className="[&_[data-slot=table-container]]:[container-type:inline-size] [&_td]:align-top [&_th]:whitespace-nowrap"
			columns={columns}
			rows={items}
			rowKey={(item) => item.variableHistoryItemKey}
			hasNextPage={hasNextPage}
			isFetchingNextPage={isFetchingNextPage}
			onVerticalScrollEndReach={onVerticalScrollEndReach}
			expandRowLabel={t('operate.processInstance.variableHistory.expandRow')}
			collapseRowLabel={t('operate.processInstance.variableHistory.collapseRow')}
			expansion={(item) => <VariableHistoryEntryDetails item={item} resolveElementName={resolveElementName} />}
			before={order === 'ASC' ? gapMarker : null}
			after={order === 'DESC' ? gapMarker : null}
		/>
	);
};

export {VariableHistoryTable};
