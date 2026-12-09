/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Fragment, useLayoutEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {useNavigate} from '@tanstack/react-router';
import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {Alert, Skeleton, Table, TableBody, TableCell, TableHead, TableHeader, TableRow} from '@camunda/design-system';
import {ChevronDown, ChevronRight, ChevronUp} from '@camunda/design-system/icons';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {InfiniteScroller} from '#/operate/shared/InfiniteScroller/InfiniteScroller';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from '../getVariableHistoryActor';
import {getVariableHistoryRowLabel} from '../getVariableHistoryRowLabel';
import {getVariableOperationLabel} from '../getVariableOperationLabel';
import {isValueUnavailable} from '../isValueUnavailable';
import {useVariableHistoryViewState} from '../useVariableHistoryViewState';
import {VariableHistoryStep} from './VariableHistoryStep';
import {VariableHistoryEntryDetails} from './VariableHistoryEntryDetails';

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
	isFetchingNextPage: boolean;
	onVerticalScrollEndReach: () => void;
};

const COLUMN_COUNT = 6;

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
	isFetchingNextPage,
	onVerticalScrollEndReach,
}) => {
	const {t} = useTranslation();
	const navigate = useNavigate();
	const scrollContainerRef = useRef<HTMLDivElement>(null);
	const {expandedRowKeys, setRowExpanded, initialScrollTop, saveScrollTop} = useVariableHistoryViewState(
		variableKey,
		listKey,
	);

	useLayoutEffect(() => {
		scrollContainerRef.current?.scrollTo({top: initialScrollTop});
	}, [initialScrollTop]);

	const nextOrder: QuerySortOrder = order === 'DESC' ? 'ASC' : 'DESC';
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
		<div
			ref={scrollContainerRef}
			className="h-full min-h-0 overflow-auto"
			onScroll={(event) => saveScrollTop(event.currentTarget.scrollTop)}
		>
			{order === 'ASC' && gapMarker}
			<Table
				size="sm"
				aria-label={t('operate.processInstance.variableHistory.list', {name: variableName})}
				containerClassName="overflow-visible rounded-none border-0 shadow-none [container-type:inline-size]"
			>
				<TableHeader className="sticky top-0 z-10 [&_th]:shadow-[inset_0_-1px_0_var(--border)]">
					<TableRow>
						<TableHead className="w-px whitespace-nowrap">
							<span className="sr-only">{t('operate.processInstance.variableHistory.expandRow')}</span>
						</TableHead>
						<TableHead>{t('operate.processInstance.variableHistory.columns.element')}</TableHead>
						<TableHead>{t('operate.processInstance.variableHistory.columns.actor')}</TableHead>
						<TableHead>{t('operate.processInstance.variableHistory.columns.operation')}</TableHead>
						<TableHead>
							<span className="block min-w-12 @min-[32rem]:min-w-36">
								{t('operate.processInstance.variableHistory.columns.value')}
							</span>
						</TableHead>
						<TableHead aria-sort={order === 'DESC' ? 'descending' : 'ascending'}>
							<button
								type="button"
								onClick={() =>
									void navigate({to: '.', search: (prev) => ({...prev, sort: `variableHistoryItemKey+${nextOrder}`})})
								}
								className="-mx-2 flex items-center gap-1 rounded px-2 py-1 font-medium hover:bg-neutral-background-subtle focus-visible:bg-neutral-background-subtle focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
							>
								{t('operate.processInstance.variableHistory.columns.time')}
								{order === 'DESC' ? (
									<ChevronDown className="size-3.5 shrink-0" aria-hidden />
								) : (
									<ChevronUp className="size-3.5 shrink-0" aria-hidden />
								)}
							</button>
						</TableHead>
					</TableRow>
				</TableHeader>
				<InfiniteScroller
					onVerticalScrollEndReach={onVerticalScrollEndReach}
					scrollableContainerRef={scrollContainerRef}
				>
					<TableBody>
						{items.map((item) => {
							const rowKey = item.variableHistoryItemKey;
							const isExpanded = expandedRowKeys.includes(rowKey);
							const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});
							const [date, time] = formatTimestamp(item.timestamp).split(' ');
							return (
								<Fragment key={rowKey}>
									<TableRow>
										<TableCell className="w-px align-top whitespace-nowrap">
											<button
												type="button"
												aria-expanded={isExpanded}
												aria-label={getVariableHistoryRowLabel(item, isExpanded, {
													t,
													getElementName: resolveElementName,
												})}
												onClick={() => setRowExpanded(rowKey, !isExpanded)}
												className="flex h-6 w-6 shrink-0 items-center justify-center rounded hover:bg-neutral-background-subtle focus-visible:bg-neutral-background-subtle focus-visible:ring-2 focus-visible:ring-ring focus-visible:outline-none"
											>
												{isExpanded ? (
													<ChevronDown className="size-4" aria-hidden />
												) : (
													<ChevronRight className="size-4" aria-hidden />
												)}
											</button>
										</TableCell>
										<TableCell className="align-top">
											<VariableHistoryStep
												elementId={item.elementId}
												elementInstanceKey={item.elementInstanceKey}
												businessObjects={businessObjects}
												resolveElementName={resolveElementName}
											/>
										</TableCell>
										<TableCell className="align-top">
											<span className="flex flex-col text-sm">
												<span
													className={
														[item.actorId, item.agentElementId].includes(actor.name) ? 'wrap-anywhere' : 'break-words'
													}
												>
													{actor.name}
												</span>
												{actor.typeLabel !== actor.name && (
													<span className="text-xs text-neutral-foreground-subtle">{actor.typeLabel}</span>
												)}
											</span>
										</TableCell>
										<TableCell className="align-top">
											<span className="text-sm">{getVariableOperationLabel(t, item.variableOperationType)}</span>
										</TableCell>
										<TableCell className="align-top">
											<div className="min-w-12 @min-[32rem]:min-w-36">
												{isValueUnavailable(item.value) ? (
													<span className="block w-0 min-w-full truncate text-sm text-neutral-foreground-subtle italic">
														{t('operate.processInstance.variableHistory.valueUnavailable')}
													</span>
												) : (
													<span className="line-clamp-3 w-0 min-w-full font-mono text-xs wrap-anywhere">
														{item.value}
													</span>
												)}
											</div>
										</TableCell>
										<TableCell className="align-top whitespace-nowrap">
											<span className="flex flex-col text-sm">
												<span>{date}</span>
												<span className="text-xs text-neutral-foreground-subtle">{time}</span>
											</span>
										</TableCell>
									</TableRow>
									{isExpanded && (
										<TableRow className="hover:bg-transparent">
											<TableCell colSpan={COLUMN_COUNT} className="bg-neutral-background-medium px-4 py-4">
												<VariableHistoryEntryDetails item={item} resolveElementName={resolveElementName} />
											</TableCell>
										</TableRow>
									)}
								</Fragment>
							);
						})}
						{isFetchingNextPage && (
							<TableRow aria-hidden className="hover:bg-transparent">
								<TableCell colSpan={COLUMN_COUNT}>
									<Skeleton className="h-4 w-full rounded" />
								</TableCell>
							</TableRow>
						)}
					</TableBody>
				</InfiniteScroller>
			</Table>
			{order === 'DESC' && gapMarker}
		</div>
	);
};

export {VariableHistoryTable};
