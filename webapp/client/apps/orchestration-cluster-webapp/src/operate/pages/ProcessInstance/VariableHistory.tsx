/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {Button, DataTableSkeleton} from '@carbon/react';
import {ArrowLeft} from '@carbon/react/icons';
import {EmptyMessage} from '#/operate/shared/EmptyMessage/EmptyMessage';
import {ErrorMessage} from '#/operate/shared/ErrorMessage/ErrorMessage';
import {isValueUnavailable} from './isValueUnavailable';
import {useVariableHistory} from './useVariableHistory';
import {VariableHistoryTable} from './VariableHistoryTable';
import {
	BackButtonContainer,
	Container,
	Count,
	Facts,
	Header,
	MessageContainer,
	Title,
	ValuePreview,
} from './variableHistory.styled';

const VariableHistory: React.FC<{variableKey: string}> = ({variableKey}) => {
	const {t} = useTranslation();
	const headingRef = useRef<HTMLHeadingElement>(null);
	const history = useVariableHistory(variableKey);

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
					<EmptyMessage
						message={t('operate.processInstance.variableHistory.emptyHeading')}
						additionalInfo={t('operate.processInstance.variableHistory.emptyDescription')}
					/>
				</MessageContainer>
			) : (
				<VariableHistoryTable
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
