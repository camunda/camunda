/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {Button, InlineLoading} from '@carbon/react';
import {Maximize} from '@carbon/react/icons';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {EmptyMessage} from '#/operate/shared/EmptyMessage/EmptyMessage';
import {ErrorMessage} from '#/operate/shared/ErrorMessage/ErrorMessage';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {getVariableOperationLabel} from './getVariableOperationLabel';
import {useVariableHistoryEntry} from './useVariableHistoryEntry';
import {useScrollIntoViewWhenReady} from './useScrollIntoViewWhenReady';
import {VariableHistoryValueDiff} from './VariableHistoryValueDiff';
import {VariableHistoryFullDiffModal} from './VariableHistoryFullDiffModal';
import {Details, DetailsActions, Meta} from './variableHistory.styled';

type Props = {
	item: VariableHistoryItem;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	nextPageCursor: string | null;
	isPlaceholderData: boolean;
	hasElementFilter: boolean;
	previousValueLabel: string;
	forbiddenInfo: string;
	shouldScrollIntoView: boolean;
	resolveElementName: (elementId: string) => string;
};

const VariableHistoryEntryDetails: React.FC<Props> = ({
	item,
	items,
	order,
	nextPageCursor,
	isPlaceholderData,
	hasElementFilter,
	previousValueLabel,
	forbiddenInfo,
	shouldScrollIntoView,
	resolveElementName,
}) => {
	const {t} = useTranslation();
	const [isFullDiffOpen, setIsFullDiffOpen] = useState(false);
	const fullDiffButtonRef = useRef<HTMLButtonElement>(null);
	const entry = useVariableHistoryEntry({
		item,
		items,
		order,
		nextPageCursor,
		isPlaceholderData,
		isElementFiltered: hasElementFilter,
	});
	const detailsRef = useScrollIntoViewWhenReady<HTMLDivElement>(entry.status === 'ready', shouldScrollIntoView);

	if (entry.status === 'loading') {
		return <InlineLoading description={t('operate.processInstance.variableHistory.loadingChange')} />;
	}

	if (entry.status === 'forbidden') {
		return (
			<EmptyMessage
				message={t('operate.processInstance.variableHistory.entryForbidden')}
				additionalInfo={forbiddenInfo}
			/>
		);
	}

	if (entry.status === 'error') {
		return (
			<Details>
				<ErrorMessage message={t('operate.processInstance.variableHistory.entryError')} />
				<DetailsActions>
					<Button kind="tertiary" size="sm" onClick={entry.retry}>
						{t('errorGenericErrorPageButtonLabel')}
					</Button>
				</DetailsActions>
			</Details>
		);
	}

	const valueDiff = (
		<VariableHistoryValueDiff
			previousValue={entry.previousValue}
			newValue={entry.newValue}
			previousValueLabel={previousValueLabel}
			isFullSize={isFullDiffOpen}
		/>
	);

	return (
		<Details ref={detailsRef}>
			{!isFullDiffOpen && valueDiff}
			<DetailsActions>
				<Button
					ref={fullDiffButtonRef}
					kind="ghost"
					size="sm"
					renderIcon={Maximize}
					onClick={() => setIsFullDiffOpen(true)}
				>
					{t(
						entry.previousValue.kind === 'initial'
							? 'operate.processInstance.variableHistory.openFullValue'
							: 'operate.processInstance.variableHistory.openFullDiff',
					)}
				</Button>
			</DetailsActions>
			<Meta>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.elementInstanceKey')}</dt>
					<dd>{item.elementInstanceKey ?? '—'}</dd>
				</div>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.operation')}</dt>
					<dd>{getVariableOperationLabel(t, item.variableOperationType)}</dd>
				</div>
			</Meta>
			<VariableHistoryFullDiffModal
				title={t('operate.processInstance.variableHistory.fullDiffTitle', {
					name: item.name,
					actor: getVariableHistoryActor(item, {t, getElementName: resolveElementName}).name,
					time: formatTimestamp(item.timestamp),
				})}
				isOpen={isFullDiffOpen}
				launcherButtonRef={fullDiffButtonRef}
				onClose={() => setIsFullDiffOpen(false)}
			>
				{isFullDiffOpen && valueDiff}
			</VariableHistoryFullDiffModal>
		</Details>
	);
};

export {VariableHistoryEntryDetails};
