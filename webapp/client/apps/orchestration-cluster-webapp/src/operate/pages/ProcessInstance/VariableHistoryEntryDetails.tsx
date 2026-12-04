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
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {ErrorMessage} from '#/operate/shared/ErrorMessage/ErrorMessage';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {getVariableHistoryActor} from './getVariableHistoryActor';
import {useVariableHistoryEntry} from './useVariableHistoryEntry';
import {VariableHistoryValueDiff} from './VariableHistoryValueDiff';
import {VariableHistoryFullDiffModal} from './VariableHistoryFullDiffModal';
import {Details, DetailsActions, Meta} from './variableHistory.styled';

type Props = {
	item: VariableHistoryItem;
	resolveElementName: (elementId: string) => string;
};

const VariableHistoryEntryDetails: React.FC<Props> = ({item, resolveElementName}) => {
	const {t} = useTranslation();
	const [isFullDiffOpen, setIsFullDiffOpen] = useState(false);
	const fullDiffButtonRef = useRef<HTMLButtonElement>(null);
	const {status, newValue, previousValue, retry} = useVariableHistoryEntry(item);
	const actor = getVariableHistoryActor(item, {t, getElementName: resolveElementName});

	if (status === 'loading') {
		return <InlineLoading description={t('operate.processInstance.variableHistory.loading')} />;
	}

	if (status === 'forbidden') {
		return (
			<ErrorMessage
				message={t('operate.processInstance.variableHistory.forbidden')}
				additionalInfo={t('operate.processInstance.variableHistory.forbiddenInfo')}
			/>
		);
	}

	if (status === 'error' || previousValue === undefined) {
		return (
			<Details>
				<ErrorMessage message={t('operate.processInstance.variableHistory.entryError')} />
				<DetailsActions>
					<Button kind="tertiary" size="sm" onClick={retry}>
						{t('errorGenericErrorPageButtonLabel')}
					</Button>
				</DetailsActions>
			</Details>
		);
	}

	return (
		<Details>
			<VariableHistoryValueDiff previousValue={previousValue} newValue={newValue} />
			<DetailsActions>
				<Button
					ref={fullDiffButtonRef}
					kind="ghost"
					size="sm"
					renderIcon={Maximize}
					onClick={() => setIsFullDiffOpen(true)}
				>
					{t('operate.processInstance.variableHistory.openFullDiff')}
				</Button>
			</DetailsActions>
			<Meta>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.actor')}</dt>
					<dd>{actor.typeLabel === actor.name ? actor.name : `${actor.name} · ${actor.typeLabel}`}</dd>
				</div>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.operationType')}</dt>
					<dd>
						{t(`operate.processInstance.variableHistory.operationTypes.${item.operationType}`, {
							defaultValue: item.operationType,
						})}
					</dd>
				</div>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.elementInstanceKey')}</dt>
					<dd>{item.elementInstanceKey ?? '—'}</dd>
				</div>
				<div>
					<dt>{t('operate.processInstance.variableHistory.meta.timestamp')}</dt>
					<dd>{formatTimestamp(item.timestamp)}</dd>
				</div>
			</Meta>
			<VariableHistoryFullDiffModal
				variableName={item.name}
				previousValue={previousValue}
				newValue={newValue ?? ''}
				isOpen={isFullDiffOpen}
				launcherButtonRef={fullDiffButtonRef}
				onClose={() => setIsFullDiffOpen(false)}
			/>
		</Details>
	);
};

export {VariableHistoryEntryDetails};
