/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect, useId, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {Badge, Button, DefinitionTooltip, Heading, IconButton, StatusIcon} from '@camunda/design-system';
import {ArrowLeft, Filter, X} from '@camunda/design-system/icons';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {useVariableHistory} from '../useVariableHistory';
import {useVariableHistoryFilterFocus} from '../useVariableHistoryFilterFocus';
import {VariableHistoryTable} from './VariableHistoryTable';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const gapTriggerRef = useRef<HTMLButtonElement>(null);
	const gapNoticeId = useId();
	const history = useVariableHistory(variableKey);
	const headingId = `variable-history-${variableKey}`;
	const gapHeading = history.gapReason === null ? undefined : t('operate.processInstance.variableHistory.gapHeading');
	const filterFocus = useVariableHistoryFilterFocus({
		headingRef,
		filterBySelection: history.filterBySelection,
		removeFilter: history.removeFilter,
	});

	useEffect(() => {
		headingRef.current?.focus();
	}, []);

	const setGapTrigger = useCallback((trigger: HTMLButtonElement | null) => {
		if (trigger === null && gapTriggerRef.current === document.activeElement) {
			headingRef.current?.focus();
		}
		gapTriggerRef.current = trigger;
	}, []);

	const linkTableToGapNotice = useCallback(
		(container: HTMLDivElement | null) => {
			if (container === null) {
				return;
			}

			let table: HTMLTableElement | null = null;
			const syncDescription = () => {
				if (!container.contains(table)) {
					table = container.querySelector('table');
					table?.setAttribute('aria-describedby', gapNoticeId);
				}
			};

			syncDescription();
			const observer = new MutationObserver(syncDescription);
			observer.observe(container, {childList: true, subtree: true});
			return () => {
				observer.disconnect();
				table?.removeAttribute('aria-describedby');
			};
		},
		[gapNoticeId],
	);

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
								<span className="block truncate font-mono text-xs leading-5">{history.currentValue}</span>
							</dd>
						</>
					)}
				</dl>
				<span
					role="status"
					aria-label={t('operate.processInstance.variableHistory.currentValue')}
					className={history.isVariableLoading ? undefined : 'sr-only'}
				>
					{history.isVariableLoading && t('operate.processInstance.variables.loadingValue')}
				</span>
				{history.variableError !== null && (
					<DataLoadErrorAlert title={history.variableError} onRetry={history.retryVariable} />
				)}
				{history.countLabel !== null && (
					<p className="m-0 text-xs text-neutral-foreground-subtle">{history.countLabel}</p>
				)}
				<p
					id={gapNoticeId}
					role="status"
					aria-label={gapHeading}
					className="m-0 text-xs text-neutral-foreground-subtle empty:sr-only"
				>
					{history.gapReason !== null && (
						<DefinitionTooltip
							ref={setGapTrigger}
							align="bottom-start"
							definition={history.gapReason}
							className="inline-flex min-h-6 items-center gap-1"
						>
							<StatusIcon variant="info" />
							{gapHeading}
						</DefinitionTooltip>
					)}
				</p>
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
									label={t('operate.processInstance.variableHistory.removeElementFilter', {
										element: history.filterLabel,
									})}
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
			{history.isForbidden ? (
				<DataLoadErrorAlert
					title={t('operate.processInstance.variableHistory.forbidden')}
					description={t('operate.processInstance.variableHistory.forbiddenInfo')}
				/>
			) : history.hasLoadError ? (
				<DataLoadErrorAlert
					title={t('operate.processInstance.variableHistory.error')}
					description={t('operate.processInstance.variableHistory.errorInfo')}
					onRetry={history.retry}
				/>
			) : (
				<>
					<div
						ref={history.gapReason === null ? undefined : linkTableToGapNotice}
						className="@container min-h-0 flex-1"
					>
						<VariableHistoryTable
							variableName={history.name}
							items={history.items}
							order={history.order}
							nextPageCursor={history.nextPageCursor}
							isPlaceholderData={history.isPlaceholderData}
							hasElementFilter={history.hasElementFilter}
							sortLabel={history.sortLabel}
							isLoading={history.isLoading}
							hasNextPage={history.hasNextPage}
							isFetchingNextPage={history.isFetchingNextPage}
							filterLabel={history.filterLabel}
							businessObjects={history.businessObjects}
							resolveElementName={history.resolveElementName}
							onRemoveFilter={filterFocus.removeFilter}
							onSort={history.toggleSort}
							onLoadNext={history.fetchNextPage}
						/>
					</div>
					{history.inlineError !== null && (
						<DataLoadErrorAlert
							title={history.inlineError}
							onRetry={history.retry}
							className="border-t border-border"
						/>
					)}
				</>
			)}
		</section>
	);
};

export {VariableHistory};
