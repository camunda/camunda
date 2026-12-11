/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import type {BusinessObject} from 'bpmn-js/lib/NavigatedViewer';
import type {ElementInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {StateIcon} from '#/operate/shared/StateIcon/shadcn.components/StateIcon';
import {TruncatedText} from '#/operate/shared/TruncatedText/shadcn.components/TruncatedText';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {ElementInstanceIcon} from './ElementInstanceIcon';
import {historyRowProps} from './historyRowOffset';

type Props = {
	rowId: string;
	item: ElementInstance;
	businessObject?: BusinessObject;
	suffix?: string;
	showTimestamp?: boolean;
};

const STATE_LABEL_KEYS = {
	FAILED: 'operate.shared.stateIcon.failed',
	INCIDENT: 'operate.shared.stateIcon.incident',
	ACTIVE: 'operate.shared.stateIcon.active',
	COMPLETED: 'operate.shared.stateIcon.completed',
	EVALUATED: 'operate.shared.stateIcon.evaluated',
	SUSPENDED: 'operate.shared.stateIcon.suspended',
	TERMINATED: 'operate.shared.stateIcon.terminated',
	UNSPECIFIED: 'operate.shared.stateIcon.unspecified',
	UNKNOWN: 'operate.shared.stateIcon.unknown',
} as const;

const HISTORY_TREE_CLASS_NAME =
	'[&_[role=treeitem]]:relative [&_[role=treeitem]]:rounded-none! [&_[role=treeitem]]:after:rounded-none! [&_[role=treeitem]>button:first-child]:ml-6';

const HistoryRowLabel: React.FC<Props> = ({rowId, item, businessObject, suffix, showTimestamp = true}) => {
	const {t} = useTranslation();
	const name = item.elementName ?? item.elementId;
	const state = item.hasIncident ? 'INCIDENT' : item.state;
	return (
		<span {...historyRowProps(rowId)} className="flex min-w-0 flex-1 items-center gap-2 overflow-hidden">
			<span className="absolute left-2 top-1/2 flex -translate-y-1/2 items-center in-data-[slot=tooltip-content]:hidden!">
				<StateIcon state={state} size={16} />
			</span>
			<ElementInstanceIcon businessObject={businessObject} root={item.type === 'PROCESS'} />
			<span className="sr-only">{t(STATE_LABEL_KEYS[state])}</span>
			<TruncatedText text={`${name}${suffix ?? ''}`} className="min-w-0 flex-1" />
			{showTimestamp && item.endDate && (
				<span className="shrink-0 text-xs text-muted-foreground">{formatTimestamp(item.endDate)}</span>
			)}
		</span>
	);
};

export {HistoryRowLabel, HISTORY_TREE_CLASS_NAME};
