/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect, useId, useRef} from 'react';
import {Trans, useTranslation} from 'react-i18next';
import {Alert, Badge, Button, EmptyState, Heading, IconButton, InlineCode, StatusIcon} from '@camunda/design-system';
import {ArrowLeft, Filter, Lock, X} from '@camunda/design-system/icons';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {useVariableHistory} from '../useVariableHistory';
import {useVariableHistoryFilterFocus} from '../useVariableHistoryFilterFocus';
import {VariableHistoryTable} from './VariableHistoryTable';
import {VariableHistoryCurrentValue} from './VariableHistoryCurrentValue';
import {VariablesForm} from './VariablesForm';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const gapNoticeId = useId();
	const history = useVariableHistory(variableKey);
	const headingId = `variable-history-${variableKey}`;
	const gapHeading = history.hasGap ? t('operate.processInstance.variableHistory.gapHeading') : undefined;
	const filterFocus = useVariableHistoryFilterFocus({
		headingRef,
		filterBySelection: history.filterBySelection,
		removeFilter: history.removeFilter,
	});

	useEffect(() => {
		headingRef.current?.focus();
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
			<header className="flex max-h-2/3 flex-col gap-1 overflow-y-auto border-b border-border px-4 pb-1">
				<div className="flex flex-wrap items-center gap-x-3">
					<Button variant="ghost" size="sm" className="-ml-2" onClick={history.back}>
						<ArrowLeft aria-hidden />
						{t('operate.processInstance.variableHistory.back')}
					</Button>
					<Heading
						as="h3"
						variant="heading-xs"
						id={headingId}
						ref={headingRef}
						tabIndex={-1}
						className="wrap-anywhere focus:outline-none focus-visible:rounded-sm focus-visible:outline-2 focus-visible:outline-[var(--ring)]"
					>
						<Trans
							i18nKey="operate.processInstance.variableHistory.heading"
							components={{code: <InlineCode>{history.name}</InlineCode>}}
						/>
					</Heading>
					{history.scopeLabel !== undefined && (
						<Badge variant="neutral" className="max-w-52 min-w-0">
							<span className="truncate" title={history.scopeLabel}>
								{history.scopeLabel}
							</span>
						</Badge>
					)}
					{history.countLabel !== null && (
						<p className="ms-auto text-xs text-neutral-foreground-subtle">{history.countLabel}</p>
					)}
				</div>
				{history.currentVariable !== undefined && (
					<VariablesForm scopeKey={history.currentVariable.scopeKey}>
						<dl className="m-0 flex flex-wrap gap-x-6 gap-y-1 text-sm">
							<div className="grid min-w-0 grow basis-56 grid-cols-[max-content_minmax(0,1fr)] items-center gap-x-2">
								<dt className="text-neutral-foreground-subtle">
									{t('operate.processInstance.variableHistory.currentValue')}
								</dt>
								<dd className="m-0 min-w-0">
									<VariableHistoryCurrentValue
										variable={history.currentVariable}
										canEdit={history.canEditCurrentVariable}
										forbiddenInfo={history.forbiddenInfo}
									/>
								</dd>
							</div>
						</dl>
					</VariablesForm>
				)}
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
				{history.isVariableForbidden && (
					<Alert
						title={t('operate.processInstance.variableHistory.currentVariableForbidden')}
						description={history.forbiddenInfo}
					/>
				)}
				<p
					id={gapNoticeId}
					role="status"
					aria-label={gapHeading}
					className="m-0 flex flex-col text-xs text-neutral-foreground-subtle empty:sr-only"
				>
					{history.hasGap && (
						<span className="inline-flex items-center gap-1">
							<StatusIcon variant="info" />
							{gapHeading}
						</span>
					)}
					{history.recordingNotice !== null && <span>{history.recordingNotice}</span>}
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
				<EmptyState
					size="sm"
					headingLevel={4}
					icon={<Lock aria-hidden />}
					heading={t('operate.processInstance.variableHistory.forbidden')}
					description={history.forbiddenInfo}
				/>
			) : history.hasLoadError ? (
				<DataLoadErrorAlert
					title={t('operate.processInstance.variableHistory.error')}
					description={t('operate.processInstance.variableHistory.errorInfo')}
					onRetry={history.retry}
				/>
			) : (
				<>
					<div ref={history.hasGap ? linkTableToGapNotice : undefined} className="@container min-h-0 flex-1">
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
							previousValueLabel={history.previousValueLabel}
							forbiddenInfo={history.forbiddenInfo}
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
