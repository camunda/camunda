/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {useTranslation} from 'react-i18next';
import {Alert, Button, Spinner} from '@camunda/design-system';
import {Maximize2} from '@camunda/design-system/icons';
import type {QuerySortOrder, VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from '../getVariableHistoryActor';
import {getVariableOperationLabel} from '../getVariableOperationLabel';
import {useVariableHistoryEntry} from '../useVariableHistoryEntry';
import {useScrollIntoViewWhenReady} from '../useScrollIntoViewWhenReady';
import {VariableHistoryValueDiff} from './VariableHistoryValueDiff';
import {VariableHistoryFullDiffModal} from './VariableHistoryFullDiffModal';

type Props = {
	item: VariableHistoryItem;
	items: VariableHistoryItem[];
	order: QuerySortOrder;
	nextPageCursor: string | null;
	isPlaceholderData: boolean;
	hasElementFilter: boolean;
	previousValueLabel: string;
	forbiddenInfo: string;
	resolveElementName: (elementId: string) => string;
};

const MetaField: React.FC<{label: string; children: React.ReactNode}> = ({label, children}) => (
	<div className="flex min-w-0 flex-col gap-0.5">
		<dt className="text-xs text-neutral-foreground-subtle">{label}</dt>
		<dd className="m-0 text-sm break-words">{children}</dd>
	</div>
);

const VariableHistoryEntryDetails: React.FC<Props> = ({
	item,
	items,
	order,
	nextPageCursor,
	isPlaceholderData,
	hasElementFilter,
	previousValueLabel,
	forbiddenInfo,
	resolveElementName,
}) => {
	const {t} = useTranslation();
	const [isFullDiffOpen, setIsFullDiffOpen] = useState(false);
	const entry = useVariableHistoryEntry({
		item,
		items,
		order,
		nextPageCursor,
		isPlaceholderData,
		isElementFiltered: hasElementFilter,
	});
	const detailsRef = useScrollIntoViewWhenReady<HTMLDivElement>(entry.status === 'ready');

	if (entry.status === 'loading') {
		return <Spinner label={t('operate.processInstance.variableHistory.loadingChange')} />;
	}

	if (entry.status === 'forbidden') {
		return <Alert title={t('operate.processInstance.variableHistory.entryForbidden')} description={forbiddenInfo} />;
	}

	if (entry.status === 'error') {
		return (
			<DataLoadErrorAlert
				className="p-0"
				title={t('operate.processInstance.variableHistory.entryError')}
				onRetry={entry.retry}
			/>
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
		<div ref={detailsRef} className="sticky left-4 flex max-w-[calc(100cqw-2rem)] flex-col gap-4 whitespace-normal">
			{!isFullDiffOpen && valueDiff}
			<div>
				<Button variant="ghost" size="sm" onClick={() => setIsFullDiffOpen(true)}>
					<Maximize2 aria-hidden />
					{t(
						entry.previousValue.kind === 'initial'
							? 'operate.processInstance.variableHistory.openFullValue'
							: 'operate.processInstance.variableHistory.openFullDiff',
					)}
				</Button>
			</div>
			<dl className="m-0 grid grid-cols-[repeat(auto-fit,minmax(10rem,1fr))] gap-3">
				<MetaField label={t('operate.processInstance.variableHistory.meta.elementInstanceKey')}>
					{item.elementInstanceKey ?? '—'}
				</MetaField>
				<MetaField label={t('operate.processInstance.variableHistory.meta.operation')}>
					{getVariableOperationLabel(t, item.variableOperationType)}
				</MetaField>
			</dl>
			{isFullDiffOpen && (
				<VariableHistoryFullDiffModal
					title={t('operate.processInstance.variableHistory.fullDiffTitle', {
						name: item.name,
						actor: getVariableHistoryActor(item, {t, getElementName: resolveElementName}).name,
						time: formatTimestamp(item.timestamp),
					})}
					onClose={() => setIsFullDiffOpen(false)}
				>
					{valueDiff}
				</VariableHistoryFullDiffModal>
			)}
		</div>
	);
};

export {VariableHistoryEntryDetails};
