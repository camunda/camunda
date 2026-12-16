/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Link} from '@carbon/react';
import {Link as RouterLink, createLink} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import type {AuditLog} from '@camunda/camunda-api-zod-schemas/8.11/audit-log';
import {
	getVariableHistoryLink,
	mapToCellEntityKeyData,
} from '#/operate/shared/OperationsLogDetailsModal/operationsLogUtils';
import {getClientConfig} from '#/shared/config/getClientConfig';

type Props = {
	item: AuditLog;
	processDefinitionName?: string | null;
	decisionDefinitionName?: string | null;
};

const ProcessInstanceLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);
const BatchOperationLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);
const DecisionInstanceLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);
const VariableHistoryLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);

const CellEntityKey: React.FC<Props> = ({item, processDefinitionName, decisionDefinitionName}) => {
	const {t} = useTranslation();
	const {link, linkLabel, label, name} = mapToCellEntityKeyData(t, item, processDefinitionName, decisionDefinitionName);
	const variableHistoryLink = getVariableHistoryLink(item);

	return (
		<div>
			<div>
				{item.entityType === 'USER_TASK' && getClientConfig().components.active.includes('tasklist') ? (
					<RouterLink
						to="/tasklist/$userTaskKey"
						params={{userTaskKey: item.entityKey}}
						title={linkLabel}
						aria-label={linkLabel}
					>
						{label}
					</RouterLink>
				) : item.entityType === 'PROCESS_INSTANCE' ? (
					<ProcessInstanceLink
						to="/operate/processes/$processInstanceId"
						params={{processInstanceId: item.entityKey}}
						title={linkLabel}
						aria-label={linkLabel}
					>
						{label}
					</ProcessInstanceLink>
				) : item.entityType === 'BATCH' ? (
					<BatchOperationLink
						to="/operate/batch-operations/$batchOperationKey"
						params={{batchOperationKey: String(item.batchOperationKey)}}
						title={linkLabel}
						aria-label={linkLabel}
					>
						{label}
					</BatchOperationLink>
				) : item.entityType === 'DECISION' && item.operationType === 'EVALUATE' ? (
					<DecisionInstanceLink
						to="/operate/decisions/$decisionInstanceId"
						params={{decisionInstanceId: item.entityKey}}
						title={linkLabel}
						aria-label={linkLabel}
					>
						{label}
					</DecisionInstanceLink>
				) : link ? (
					<Link href={link} title={linkLabel} aria-label={linkLabel}>
						{label}
					</Link>
				) : (
					label
				)}
			</div>
			{item.entityDescription?.trim() || <em>{name}</em>}
			{variableHistoryLink !== null && (
				<div>
					<VariableHistoryLink
						to="/operate/processes/$processInstanceId/variables"
						params={{processInstanceId: variableHistoryLink.processInstanceId}}
						search={variableHistoryLink.search}
						aria-label={t('operate.processInstance.variableHistory.viewHistory', {
							name: variableHistoryLink.variableName,
						})}
					>
						{t('operate.operationsLog.entityLinks.viewHistory')}
					</VariableHistoryLink>
				</div>
			)}
		</div>
	);
};

export {CellEntityKey};
