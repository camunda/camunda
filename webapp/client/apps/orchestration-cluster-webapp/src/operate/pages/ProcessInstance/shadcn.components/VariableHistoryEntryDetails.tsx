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
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from '../getVariableHistoryActor';
import {useVariableHistoryEntry} from '../useVariableHistoryEntry';
import {VariableHistoryValueDiff} from './VariableHistoryValueDiff';
import {VariableHistoryFullDiffModal} from './VariableHistoryFullDiffModal';

type Props = {
	item: VariableHistoryItem;
	resolveElementName: (elementId: string) => string;
};

const MetaField: React.FC<{label: string; children: React.ReactNode}> = ({label, children}) => (
	<div className="flex min-w-0 flex-col gap-0.5">
		<dt className="text-xs text-neutral-foreground-subtle">{label}</dt>
		<dd className="m-0 text-sm break-words">{children}</dd>
	</div>
);

const VariableHistoryEntryDetails: React.FC<Props> = ({item, resolveElementName}) => {
	const {t} = useTranslation();
	const [isFullDiffOpen, setIsFullDiffOpen] = useState(false);
	const {status, newValue, previousValue, retry} = useVariableHistoryEntry(item);
	const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});

	if (status === 'loading') {
		return (
			<div className="flex items-center gap-2 text-sm">
				<Spinner />
				{t('operate.processInstance.variableHistory.loading')}
			</div>
		);
	}

	if (status === 'forbidden') {
		return (
			<Alert
				variant="destructive"
				title={t('operate.processInstance.variableHistory.forbidden')}
				description={t('operate.processInstance.variableHistory.forbiddenInfo')}
			/>
		);
	}

	if (status === 'error' || previousValue === undefined) {
		return (
			<DataLoadErrorAlert
				className="p-0"
				title={t('operate.processInstance.variableHistory.entryError')}
				onRetry={retry}
			/>
		);
	}

	return (
		<div className="sticky left-4 flex max-w-[calc(100cqw-2rem)] flex-col gap-4 whitespace-normal">
			<VariableHistoryValueDiff previousValue={previousValue} newValue={newValue} />
			<div>
				<Button variant="ghost" size="sm" onClick={() => setIsFullDiffOpen(true)}>
					<Maximize2 aria-hidden />
					{t('operate.processInstance.variableHistory.openFullDiff')}
				</Button>
			</div>
			<dl className="m-0 grid grid-cols-[repeat(auto-fit,minmax(10rem,1fr))] gap-3">
				<MetaField label={t('operate.processInstance.variableHistory.meta.actor')}>
					{actor.typeLabel === actor.name ? actor.name : `${actor.name} · ${actor.typeLabel}`}
				</MetaField>
				<MetaField label={t('operate.processInstance.variableHistory.meta.operationType')}>
					{t(`operate.processInstance.variableHistory.operationTypes.${item.operationType}`, {
						defaultValue: item.operationType,
					})}
				</MetaField>
				<MetaField label={t('operate.processInstance.variableHistory.meta.elementInstanceKey')}>
					{item.elementInstanceKey ?? '—'}
				</MetaField>
				<MetaField label={t('operate.processInstance.variableHistory.meta.timestamp')}>
					{formatTimestamp(item.timestamp)}
				</MetaField>
			</dl>
			{isFullDiffOpen && (
				<VariableHistoryFullDiffModal
					variableName={item.name}
					previousValue={previousValue.kind === 'value' ? previousValue.value : ''}
					newValue={newValue ?? ''}
					onClose={() => setIsFullDiffOpen(false)}
				/>
			)}
		</div>
	);
};

export {VariableHistoryEntryDetails};
