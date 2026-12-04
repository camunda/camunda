/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {Button, DataTableSkeleton, IconButton, Tag} from '@carbon/react';
import {ArrowLeft, Close, Filter} from '@carbon/react/icons';
import {EmptyMessage} from '#/operate/shared/EmptyMessage/EmptyMessage';
import {ErrorMessage} from '#/operate/shared/ErrorMessage/ErrorMessage';
import {isValueUnavailable} from './isValueUnavailable';
import {useVariableHistory} from './useVariableHistory';
import {useVariableHistoryFilterFocus} from './useVariableHistoryFilterFocus';
import {VariableHistoryTable} from './VariableHistoryTable';
import {
	BackButtonContainer,
	Container,
	Count,
	Facts,
	FilterChip,
	FilterControls,
	Header,
	MessageContainer,
	Title,
	ValuePreview,
} from './variableHistory.styled';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const history = useVariableHistory(variableKey);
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
		<Container aria-labelledby={`variable-history-${variableKey}`}>
			<Header>
				<BackButtonContainer>
					<Button kind="ghost" size="sm" renderIcon={ArrowLeft} onClick={history.back}>
						{t('operate.processInstance.variableHistory.back')}
					</Button>
				</BackButtonContainer>
				<Title id={`variable-history-${variableKey}`} ref={headingRef} tabIndex={-1}>
					{t('operate.processInstance.variableHistory.heading', {name: history.name})}
				</Title>
				<Facts>
					{history.scopeLabel !== undefined && (
						<>
							<dt>{t('operate.processInstance.variableHistory.scope')}</dt>
							<dd>{history.scopeLabel}</dd>
						</>
					)}
					{history.currentValue !== undefined && (
						<>
							<dt>{t('operate.processInstance.variableHistory.currentValue')}</dt>
							<dd>
								<ValuePreview $isUnavailable={isValueUnavailable(history.currentValue)}>
									{isValueUnavailable(history.currentValue)
										? t('operate.processInstance.variableHistory.valueUnavailable')
										: history.currentValue}
								</ValuePreview>
							</dd>
						</>
					)}
				</Facts>
				{history.items.length > 0 && (
					<Count>
						{history.hasMoreTotalItems
							? t('operate.processInstance.variableHistory.countLowerBound', {
									loaded: history.items.length,
									count: history.totalItems,
								})
							: t('operate.processInstance.variableHistory.count', {
									loaded: history.items.length,
									count: history.totalItems,
								})}
					</Count>
				)}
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
									label={t('operate.processInstance.variableHistory.removeFilter')}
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
					<ErrorMessage
						message={t('operate.processInstance.variableHistory.forbidden')}
						additionalInfo={t('operate.processInstance.variableHistory.forbiddenInfo')}
					/>
				</MessageContainer>
			) : history.error !== null ? (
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
						<EmptyMessage
							message={t('operate.processInstance.variableHistory.emptyFiltered', {element: history.filterLabel})}
						/>
					)}
				</MessageContainer>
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
					onVerticalScrollEndReach={history.fetchNextPage}
				/>
			)}
		</Container>
	);
};

export {VariableHistory};
