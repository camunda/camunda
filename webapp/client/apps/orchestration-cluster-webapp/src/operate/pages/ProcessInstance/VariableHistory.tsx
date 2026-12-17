/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useId, useRef} from 'react';
import {Trans, useTranslation} from 'react-i18next';
import {Button, DataTableSkeleton, IconButton, Tag} from '@carbon/react';
import {ArrowLeft, Close, Filter, InformationFilled} from '@carbon/react/icons';
import {EmptyMessage} from '#/operate/shared/EmptyMessage/EmptyMessage';
import {ErrorMessage} from '#/operate/shared/ErrorMessage/ErrorMessage';
import {useVariableHistory} from './useVariableHistory';
import {useVariableHistoryFilterFocus} from './useVariableHistoryFilterFocus';
import {VariableHistoryTable} from './VariableHistoryTable';
import {VariableHistoryError} from './VariableHistoryError';
import {VariableHistoryCurrentValue} from './VariableHistoryCurrentValue';
import {VariablesForm} from './VariablesForm';
import {
	BackButton,
	Container,
	Count,
	Facts,
	FilterChip,
	FilterControls,
	Header,
	GapHeading,
	HeaderNote,
	HeadingRow,
	InlineCode,
	MessageContainer,
	Title,
} from './variableHistory.styled';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const history = useVariableHistory(variableKey);
	const headingId = `variable-history-${variableKey}`;
	const gapNoticeId = useId();
	const gapHeading = history.hasGap ? t('operate.processInstance.variableHistory.gapHeading') : undefined;
	const filterFocus = useVariableHistoryFilterFocus({
		headingRef,
		filterBySelection: history.filterBySelection,
		removeFilter: history.removeFilter,
	});

	useEffect(() => {
		headingRef.current?.focus();
	}, []);

	return (
		<Container aria-labelledby={headingId}>
			<Header>
				<HeadingRow>
					<BackButton kind="ghost" size="sm" renderIcon={ArrowLeft} onClick={history.back}>
						{t('operate.processInstance.variableHistory.back')}
					</BackButton>
					<Title id={headingId} ref={headingRef} tabIndex={-1}>
						<Trans
							i18nKey="operate.processInstance.variableHistory.heading"
							components={{code: <InlineCode>{history.name}</InlineCode>}}
						/>
					</Title>
					{history.scopeLabel !== undefined && (
						<Tag type="gray" size="sm">
							{history.scopeLabel}
						</Tag>
					)}
					{history.countLabel !== null && <Count>{history.countLabel}</Count>}
				</HeadingRow>
				{history.currentVariable !== undefined && (
					<VariablesForm scopeKey={history.currentVariable.scopeKey}>
						<Facts>
							<div>
								<dt>{t('operate.processInstance.variableHistory.currentValue')}</dt>
								<dd>
									<VariableHistoryCurrentValue
										variable={history.currentVariable}
										canEdit={history.canEditCurrentVariable}
										forbiddenInfo={history.forbiddenInfo}
									/>
								</dd>
							</div>
						</Facts>
					</VariablesForm>
				)}
				<span
					role="status"
					aria-label={t('operate.processInstance.variableHistory.currentValue')}
					className={history.isVariableLoading ? undefined : 'cds--visually-hidden'}
				>
					{history.isVariableLoading && t('operate.processInstance.variables.loadingValue')}
				</span>
				{history.variableError !== null && (
					<VariableHistoryError title={history.variableError} onRetry={history.retryVariable} />
				)}
				{history.isVariableForbidden && (
					<HeaderNote>
						<span>{t('operate.processInstance.variableHistory.currentVariableForbidden')}</span>
						<span>{history.forbiddenInfo}</span>
					</HeaderNote>
				)}
				<HeaderNote
					id={gapNoticeId}
					role="status"
					aria-label={gapHeading}
					className={history.recordingNotice === null ? 'cds--visually-hidden' : undefined}
				>
					{history.hasGap && (
						<GapHeading>
							<InformationFilled aria-hidden />
							{gapHeading}
						</GapHeading>
					)}
					{history.recordingNotice !== null && <span>{history.recordingNotice}</span>}
				</HeaderNote>
				{(history.filterLabel !== null || history.selectionLabel !== null) && (
					<FilterControls>
						{history.filterLabel !== null && (
							<FilterChip>
								<Tag type="gray" size="sm">
									{t('operate.processInstance.variableHistory.filteredBy', {element: history.filterLabel})}
								</Tag>
								<IconButton
									ref={filterFocus.removeFilterButtonRef}
									kind="ghost"
									size="sm"
									label={t('operate.processInstance.variableHistory.removeElementFilter', {
										element: history.filterLabel,
									})}
									onClick={filterFocus.removeFilter}
								>
									<Close />
								</IconButton>
							</FilterChip>
						)}
						{history.selectionLabel !== null && (
							<Button
								ref={filterFocus.filterButtonRef}
								kind="ghost"
								size="sm"
								renderIcon={Filter}
								onClick={filterFocus.filterBySelection}
							>
								{t('operate.processInstance.variableHistory.filterByElement', {element: history.selectionLabel})}
							</Button>
						)}
					</FilterControls>
				)}
			</Header>
			{history.isForbidden ? (
				<MessageContainer>
					<EmptyMessage
						message={t('operate.processInstance.variableHistory.forbidden')}
						additionalInfo={history.forbiddenInfo}
					/>
				</MessageContainer>
			) : history.hasLoadError ? (
				<MessageContainer>
					<ErrorMessage
						message={t('operate.processInstance.variableHistory.error')}
						additionalInfo={t('operate.processInstance.variableHistory.errorInfo')}
					/>
					<Button kind="tertiary" size="sm" onClick={history.retry}>
						{t('errorGenericErrorPageButtonLabel')}
					</Button>
				</MessageContainer>
			) : history.isLoading ? (
				<DataTableSkeleton columnCount={5} rowCount={5} showHeader={false} showToolbar={false} />
			) : history.items.length === 0 ? (
				<MessageContainer>
					{history.filterLabel === null ? (
						<EmptyMessage
							message={t('operate.processInstance.variableHistory.emptyHeading')}
							additionalInfo={t('operate.processInstance.variableHistory.emptyDescription')}
						/>
					) : (
						<>
							<EmptyMessage
								message={t('operate.processInstance.variableHistory.emptyFiltered', {element: history.filterLabel})}
							/>
							<Button kind="tertiary" size="sm" onClick={filterFocus.removeFilter}>
								{t('operate.processInstance.variableHistory.removeFilter')}
							</Button>
						</>
					)}
				</MessageContainer>
			) : (
				<VariableHistoryTable
					variableKey={variableKey}
					variableName={history.name}
					items={history.items}
					order={history.order}
					nextPageCursor={history.nextPageCursor}
					isPlaceholderData={history.isPlaceholderData}
					hasElementFilter={history.hasElementFilter}
					sortLabel={history.sortLabel}
					businessObjects={history.businessObjects}
					gapNoticeId={history.hasGap ? gapNoticeId : undefined}
					previousValueLabel={history.previousValueLabel}
					forbiddenInfo={history.forbiddenInfo}
					resolveElementName={history.resolveElementName}
					onSort={history.toggleSort}
					onVerticalScrollEndReach={history.fetchNextPage}
				/>
			)}
			{history.inlineError !== null && <VariableHistoryError title={history.inlineError} onRetry={history.retry} />}
		</Container>
	);
};

export {VariableHistory};
