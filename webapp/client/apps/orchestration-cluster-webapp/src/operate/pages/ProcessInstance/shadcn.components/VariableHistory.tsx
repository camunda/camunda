/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {Badge, Button, EmptyState, Heading, IconButton, Spinner} from '@camunda/design-system';
import {ArrowLeft, Filter, History, X} from '@camunda/design-system/icons';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {isValueUnavailable} from '../isValueUnavailable';
import {useVariableHistory} from '../useVariableHistory';
import {useVariableHistoryFilterFocus} from '../useVariableHistoryFilterFocus';
import {VariableHistoryTable} from './VariableHistoryTable';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const history = useVariableHistory(variableKey);
	const headingId = `variable-history-${variableKey}`;
	const filterFocus = useVariableHistoryFilterFocus({
		filterLabel: history.filterLabel,
		headingRef,
		filterBySelection: history.filterBySelection,
		removeFilter: history.removeFilter,
	});

	useEffect(() => {
		headingRef.current?.focus();
	}, []);

	return (
		<section aria-labelledby={headingId} className="flex h-full min-h-0 flex-col">
			<header className="flex flex-col gap-2 border-b border-border px-4 pt-2 pb-3">
				<div className="-ml-2">
					<Button variant="ghost" size="sm" onClick={history.back}>
						<ArrowLeft aria-hidden />
						{t('operate.processInstance.variableHistory.back')}
					</Button>
				</div>
				<Heading
					as="h3"
					variant="heading-xs"
					id={headingId}
					ref={headingRef}
					tabIndex={-1}
					className="break-words focus:outline-none focus-visible:rounded-sm focus-visible:outline-2 focus-visible:outline-[var(--ring)]"
				>
					{t('operate.processInstance.variableHistory.heading', {name: history.name})}
				</Heading>
				<dl className="m-0 grid grid-cols-[max-content_minmax(0,1fr)] gap-x-4 gap-y-1 text-sm">
					{history.scopeLabel !== undefined && (
						<>
							<dt className="text-neutral-foreground-subtle">{t('operate.processInstance.variableHistory.scope')}</dt>
							<dd className="m-0">{history.scopeLabel}</dd>
						</>
					)}
					{history.currentValue !== undefined && (
						<>
							<dt className="text-neutral-foreground-subtle">
								{t('operate.processInstance.variableHistory.currentValue')}
							</dt>
							<dd className="m-0 min-w-0">
								{isValueUnavailable(history.currentValue) ? (
									<span className="text-neutral-foreground-subtle italic">
										{t('operate.processInstance.variableHistory.valueUnavailable')}
									</span>
								) : (
									<span className="block truncate font-mono text-xs leading-5">{history.currentValue}</span>
								)}
							</dd>
						</>
					)}
				</dl>
				{history.items.length > 0 && (
					<p className="m-0 text-xs text-neutral-foreground-subtle">
						{history.hasMoreTotalItems
							? t('operate.processInstance.variableHistory.countLowerBound', {
									loaded: history.items.length,
									count: history.totalItems,
								})
							: t('operate.processInstance.variableHistory.count', {
									loaded: history.items.length,
									count: history.totalItems,
								})}
					</p>
				)}
				{(history.filterLabel !== null || history.selectionLabel !== null) && (
					<div className="flex flex-wrap items-center gap-2">
						{history.filterLabel !== null && (
							<span className="flex min-w-0 items-center gap-0.5">
								<Badge variant="info" className="max-w-full min-w-0">
									<span className="truncate">
										{t('operate.processInstance.variableHistory.filteredBy', {element: history.filterLabel})}
									</span>
								</Badge>
								<IconButton
									ref={filterFocus.removeFilterButtonRef}
									variant="ghost"
									size="xs"
									icon={X}
									label={t('operate.processInstance.variableHistory.removeFilter')}
									onClick={filterFocus.removeFilter}
								/>
							</span>
						)}
						{history.selectionLabel !== null && (
							<Button
								ref={filterFocus.filterButtonRef}
								variant="ghost"
								size="sm"
								className="max-w-full"
								onClick={filterFocus.filterBySelection}
							>
								<Filter aria-hidden />
								<span className="truncate">
									{t('operate.processInstance.variableHistory.filterByElement', {element: history.selectionLabel})}
								</span>
							</Button>
						)}
					</div>
				)}
			</header>
			<div className="relative min-h-0 flex-1">
				{history.isForbidden ? (
					<DataLoadErrorAlert
						title={t('operate.processInstance.variableHistory.forbidden')}
						description={t('operate.processInstance.variableHistory.forbiddenInfo')}
					/>
				) : history.error !== null ? (
					<DataLoadErrorAlert
						title={t('operate.processInstance.variableHistory.error')}
						description={t('operate.processInstance.variableHistory.errorInfo')}
						onRetry={history.retry}
					/>
				) : history.isLoading ? (
					<div className="flex h-full items-center justify-center">
						<Spinner />
					</div>
				) : history.items.length === 0 ? (
					<div className="flex h-full items-center justify-center p-4">
						{history.filterLabel === null ? (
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
								heading={t('operate.processInstance.variableHistory.emptyFiltered', {element: history.filterLabel})}
							/>
						)}
					</div>
				) : (
					<VariableHistoryTable
						variableKey={variableKey}
						listKey={history.listKey}
						variableName={history.name}
						items={history.items}
						order={history.order}
						hasGap={history.hasGap}
						unrecordedSourcesMessage={history.unrecordedSourcesMessage}
						businessObjects={history.businessObjects}
						resolveElementName={history.resolveElementName}
						isFetchingNextPage={history.isFetchingNextPage}
						onVerticalScrollEndReach={history.fetchNextPage}
					/>
				)}
			</div>
		</section>
	);
};

export {VariableHistory};
