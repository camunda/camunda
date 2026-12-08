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
import {useVariableHistory} from './useVariableHistory';
import {VariableHistoryTable} from './VariableHistoryTable';
import {VariableHistoryError} from './VariableHistoryError';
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
	const headingId = `variable-history-${variableKey}`;

	useEffect(() => {
		headingRef.current?.focus();
	}, []);

	return (
		<Container aria-labelledby={headingId}>
			<Header>
				<BackButtonContainer>
					<Button
						kind="ghost"
						size="sm"
						hasIconOnly
						renderIcon={ArrowLeft}
						iconDescription={t('operate.processInstance.variableHistory.back')}
						tooltipPosition="right"
						onClick={history.back}
					/>
				</BackButtonContainer>
				<Title id={headingId} ref={headingRef} tabIndex={-1}>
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
								<ValuePreview>{history.currentValue}</ValuePreview>
							</dd>
						</>
					)}
				</Facts>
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
				{history.countLabel !== null && <Count>{history.countLabel}</Count>}
			</Header>
			{history.isForbidden ? (
				<MessageContainer>
					<ErrorMessage
						message={t('operate.processInstance.variableHistory.forbidden')}
						additionalInfo={t('operate.processInstance.variableHistory.forbiddenInfo')}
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
				<DataTableSkeleton columnCount={6} rowCount={5} showHeader={false} showToolbar={false} />
			) : history.items.length === 0 ? (
				<MessageContainer>
					<EmptyMessage
						message={t('operate.processInstance.variableHistory.emptyHeading')}
						additionalInfo={t('operate.processInstance.variableHistory.emptyDescription')}
					/>
				</MessageContainer>
			) : (
				<VariableHistoryTable
					variableKey={variableKey}
					variableName={history.name}
					items={history.items}
					order={history.order}
					nextPageCursor={history.nextPageCursor}
					isPlaceholderData={history.isPlaceholderData}
					sortLabel={history.sortLabel}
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
