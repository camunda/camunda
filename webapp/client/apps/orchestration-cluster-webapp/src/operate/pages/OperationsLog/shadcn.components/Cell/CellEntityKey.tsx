/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_DECISIONS_BASE, OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {createLink} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {Link} from '@camunda/design-system';
import type {AuditLog} from '@camunda/camunda-api-zod-schemas/8.11/audit-log';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {mapToCellEntityKeyData} from '#/operate/shared/OperationsLogDetailsModal/operationsLogUtils';

type Props = {
	item: AuditLog;
	processDefinitionName?: string | null;
	decisionDefinitionName?: string | null;
	tenantId?: string;
};

const EntityLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);

const CellEntityKey: React.FC<Props> = ({item, processDefinitionName, decisionDefinitionName, tenantId}) => {
	const {t} = useTranslation();
	const {linkLabel, label, name} = mapToCellEntityKeyData(t, item, processDefinitionName, decisionDefinitionName);

	const renderKey = () => {
		if (item.entityType === 'USER_TASK' && getClientConfig().components.active.includes('tasklist')) {
			return (
				<EntityLink
					to="/tasklist/$userTaskKey"
					params={{userTaskKey: item.entityKey}}
					title={linkLabel}
					aria-label={linkLabel}
				>
					{label}
				</EntityLink>
			);
		}
		if (item.entityType === 'PROCESS_INSTANCE') {
			return (
				<EntityLink
					to={`${OPERATE_PROCESSES_BASE}/$processInstanceId` as const}
					params={{processInstanceId: item.entityKey}}
					search={{tenantId}}
					title={linkLabel}
					aria-label={linkLabel}
				>
					{label}
				</EntityLink>
			);
		}
		if (item.entityType === 'BATCH' && item.batchOperationKey) {
			return (
				<EntityLink
					to={'/operate/batch-operations/$batchOperationKey'}
					params={{batchOperationKey: String(item.batchOperationKey)}}
					title={linkLabel}
					aria-label={linkLabel}
				>
					{label}
				</EntityLink>
			);
		}
		if (item.entityType === 'DECISION' && item.operationType === 'EVALUATE') {
			return (
				<EntityLink
					to={`${OPERATE_DECISIONS_BASE}/$decisionInstanceId` as const}
					params={{decisionInstanceId: item.entityKey}}
					search={{tenantId}}
					title={linkLabel}
					aria-label={linkLabel}
				>
					{label}
				</EntityLink>
			);
		}
		return label;
	};

	return (
		<div>
			<div>{renderKey()}</div>
			{item.entityDescription?.trim() || <em>{name}</em>}
		</div>
	);
};

export {CellEntityKey};
