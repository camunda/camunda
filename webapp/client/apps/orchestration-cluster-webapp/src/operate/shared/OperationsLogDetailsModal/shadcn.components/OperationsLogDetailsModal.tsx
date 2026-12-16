/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_BASE} from '#/shared/operateBase';
import {Heading, InlineCode, Link, Sheet, SheetContent, SheetHeader, SheetTitle} from '@camunda/design-system';
import {
	ArrowRight,
	CalendarClock,
	CircleCheck,
	KeyRound,
	Layers,
	Network,
	Radio,
	UserRound,
	Wrench,
} from '@camunda/design-system/icons';
import {createLink} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import type {AuditLog, AuditLogEntityType} from '@camunda/camunda-api-zod-schemas/8.11/audit-log';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {spaceAndCapitalize} from '#/operate/shared/utils/spaceAndCapitalize';
import {cn} from '#/shared/cn';
import {AiAgentIcon} from '#/operate/shared/OperationsLogDetailsModal/AiAgentIcon';
import {McpIcon} from '#/operate/shared/OperationsLogDetailsModal/McpIcon';
import {
	formatBatchTitle,
	formatModalHeading,
	getVariableHistoryLink,
	hasActorIcon,
	isValidProcessInstanceKey,
	mapToCellDetailsData,
	mapToCellEntityKeyData,
} from '#/operate/shared/OperationsLogDetailsModal/operationsLogUtils';
import {ActorIcon} from './ActorIcon';
import {OperationsLogResultIcon} from './OperationsLogResultIcon';

type Props = {
	isOpen: boolean;
	onClose: () => void;
	auditLog: AuditLog;
};

type DetailsModalState = {
	isOpen: boolean;
	auditLog?: AuditLog;
};

type RowProps = {
	icon?: React.ReactNode;
	label: React.ReactNode;
	children: React.ReactNode;
	noWrapLabel?: boolean;
	borderBottom?: boolean;
};

const PARENT_ENTITY_TYPES: AuditLogEntityType[] = ['USER_TASK', 'INCIDENT', 'VARIABLE'];
const EntityLink = createLink<React.FC<React.ComponentProps<'a'>>>(Link);

function Row({icon, label, children, noWrapLabel = false, borderBottom = true}: RowProps) {
	return (
		<div
			className={cn('grid min-h-11 grid-cols-[minmax(0,50%)_minmax(0,1fr)] items-center gap-4 px-0', {
				'border-b border-border': borderBottom,
			})}
		>
			<dt className={cn('flex items-center gap-2 py-2 pr-4', {'whitespace-nowrap': noWrapLabel})}>
				{icon}
				{label}
			</dt>
			<dd className="min-w-0 py-2">{children}</dd>
		</div>
	);
}

function SectionHeading({children}: {children: React.ReactNode}) {
	return (
		<Heading as="h3" variant="heading-xs" className="py-[15px]">
			{children}
		</Heading>
	);
}

function renderEntityKey(
	auditLog: AuditLog,
	entityKeyData: ReturnType<typeof mapToCellEntityKeyData>,
): React.ReactNode {
	if (auditLog.entityType === 'USER_TASK') {
		return (
			<EntityLink
				to="/tasklist/$userTaskKey"
				params={{userTaskKey: auditLog.entityKey}}
				title={entityKeyData.linkLabel}
				aria-label={entityKeyData.linkLabel}
			>
				{entityKeyData.label}
			</EntityLink>
		);
	}

	if (auditLog.entityType === 'PROCESS_INSTANCE') {
		return (
			<EntityLink
				to={`${OPERATE_BASE}/processes/$processInstanceId` as const}
				params={{processInstanceId: auditLog.entityKey}}
				title={entityKeyData.linkLabel}
				aria-label={entityKeyData.linkLabel}
			>
				{entityKeyData.label}
			</EntityLink>
		);
	}

	if (auditLog.entityType === 'BATCH') {
		if (!auditLog.batchOperationKey) {
			return entityKeyData.label;
		}

		return (
			<EntityLink
				to={`${OPERATE_BASE}/batch-operations/$batchOperationKey` as const}
				params={{batchOperationKey: auditLog.batchOperationKey}}
				title={entityKeyData.linkLabel}
				aria-label={entityKeyData.linkLabel}
			>
				{entityKeyData.label}
			</EntityLink>
		);
	}

	if (auditLog.entityType === 'DECISION' && auditLog.operationType === 'EVALUATE') {
		return (
			<EntityLink
				to={`${OPERATE_BASE}/decisions/$decisionInstanceId` as const}
				params={{decisionInstanceId: auditLog.entityKey}}
				title={entityKeyData.linkLabel}
				aria-label={entityKeyData.linkLabel}
			>
				{entityKeyData.label}
			</EntityLink>
		);
	}

	return entityKeyData.label;
}

const OperationsLogDetailsModal: React.FC<Props> = ({isOpen, onClose, auditLog}) => {
	const {t} = useTranslation();
	const entityKeyData = mapToCellEntityKeyData(
		t,
		auditLog,
		auditLog.processDefinitionId,
		auditLog.decisionDefinitionId,
	);
	const detailsData = mapToCellDetailsData(t, auditLog);
	const variableHistoryLink = getVariableHistoryLink(auditLog);

	return (
		<Sheet
			open={isOpen}
			onOpenChange={(open) => {
				if (!open) {
					onClose();
				}
			}}
		>
			<SheetContent side="right" className="max-w-lg" aria-describedby={undefined}>
				<SheetHeader>
					<SheetTitle>{formatModalHeading(auditLog)}</SheetTitle>
				</SheetHeader>
				<div className="min-h-0 flex-1 space-y-4 overflow-y-auto px-4 pb-4">
					{auditLog.entityType !== 'BATCH' && auditLog.batchOperationKey ? (
						<p className="flex items-center gap-2">
							<Layers aria-hidden="true" className="size-4 shrink-0" />
							<span>{t('operate.operationsLog.modal.partOfBatch')}</span>
							<EntityLink
								to={`${OPERATE_BASE}/batch-operations/$batchOperationKey` as const}
								params={{batchOperationKey: auditLog.batchOperationKey}}
							>
								{t('operate.operationsLog.modal.viewBatchOperationDetailsLink')}
							</EntityLink>
						</p>
					) : null}
					<dl className="border-y border-border">
						<Row
							icon={<CircleCheck aria-hidden="true" className="size-4 shrink-0" />}
							label={t('operate.operationsLog.modal.status')}
							noWrapLabel
						>
							<div className="flex items-center gap-2">
								<OperationsLogResultIcon state={auditLog.result} data-testid={`${auditLog.auditLogKey}-icon`} />
								<span>{spaceAndCapitalize(auditLog.result)}</span>
							</div>
						</Row>
						<Row
							icon={<UserRound aria-hidden="true" className="size-4 shrink-0" />}
							label={t('operate.operationsLog.modal.actor')}
						>
							<div className="space-y-3">
								{!hasActorIcon(auditLog) ? (
									<span>{auditLog.actorId}</span>
								) : (
									<div className="flex items-center gap-2">
										<ActorIcon auditLog={auditLog} aria-hidden="true" className="size-4 shrink-0" />
										<InlineCode className="break-all">{auditLog.actorId}</InlineCode>
									</div>
								)}
								{auditLog.agentElementId ? (
									<div className="flex items-center gap-2">
										<AiAgentIcon aria-hidden="true" className="size-4 shrink-0" />
										<InlineCode className="break-all">{auditLog.agentElementId}</InlineCode>
									</div>
								) : null}
								{auditLog.inboundChannelType ? (
									<div className="flex items-center gap-2">
										{auditLog.inboundChannelType === 'MCP' ? (
											<McpIcon aria-hidden="true" className="size-4 shrink-0" data-testid="mcp-icon" />
										) : (
											<Radio aria-hidden="true" className="size-4 shrink-0" />
										)}
										<span>
											{t('operate.operationsLog.modal.inboundChannel')}{' '}
											<InlineCode className="break-all">{auditLog.inboundChannelType}</InlineCode>
										</span>
									</div>
								) : null}
								{auditLog.inboundChannelToolName ? (
									<div className="flex items-center gap-2">
										<Wrench aria-hidden="true" className="size-4 shrink-0" />
										<span>
											{t('operate.operationsLog.modal.inboundChannelToolName')}{' '}
											<InlineCode className="break-all">{auditLog.inboundChannelToolName}</InlineCode>
										</span>
									</div>
								) : null}
							</div>
						</Row>
						<Row
							icon={<KeyRound aria-hidden="true" className="size-4 shrink-0" />}
							label={t('operate.operationsLog.modal.entityKey')}
							noWrapLabel
						>
							<span>
								{renderEntityKey(auditLog, entityKeyData)} {auditLog.entityDescription?.trim() || entityKeyData.name}
							</span>
							{variableHistoryLink !== null && (
								<div>
									<EntityLink
										to={`${OPERATE_BASE}/processes/$processInstanceId/variables` as const}
										params={{processInstanceId: variableHistoryLink.processInstanceId}}
										search={variableHistoryLink.search}
										aria-label={t('operate.processInstance.variableHistory.viewHistory', {
											name: variableHistoryLink.variableName,
										})}
									>
										{t('operate.operationsLog.entityLinks.viewHistory')}
									</EntityLink>
								</div>
							)}
						</Row>
						{PARENT_ENTITY_TYPES.includes(auditLog.entityType) &&
						isValidProcessInstanceKey(auditLog.processInstanceKey) ? (
							<Row
								icon={<Network aria-hidden="true" className="size-4 shrink-0" />}
								label={t('operate.operationsLog.modal.parentEntity')}
								noWrapLabel
							>
								<span>
									<EntityLink
										to={`${OPERATE_BASE}/processes/$processInstanceId` as const}
										params={{processInstanceId: auditLog.processInstanceKey}}
										aria-label={t('operate.operationsLog.entityLinks.viewProcessInstance', {
											key: auditLog.processInstanceKey,
										})}
									>
										{auditLog.processInstanceKey}
									</EntityLink>{' '}
									<em>{auditLog.processDefinitionId}</em>
								</span>
							</Row>
						) : null}
						<Row
							icon={<CalendarClock aria-hidden="true" className="size-4 shrink-0" />}
							label={t('operate.operationsLog.modal.date')}
							noWrapLabel
							borderBottom={false}
						>
							{formatTimestamp(auditLog.timestamp)}
						</Row>
					</dl>
					{auditLog.entityType === 'BATCH' ? (
						<section>
							<SectionHeading>{t('operate.operationsLog.modal.appliedTo')}</SectionHeading>
							<dl className="border-y border-border">
								<Row
									icon={<Layers aria-hidden="true" className="size-4 shrink-0" />}
									label={
										<span className="flex items-center gap-1.5">
											<span>
												{t('operate.operationsLog.modal.multiple')}{' '}
												{formatBatchTitle(t, auditLog.batchOperationType ?? undefined)}
											</span>
											<InlineCode className="break-all">{auditLog.batchOperationKey}</InlineCode>
										</span>
									}
									noWrapLabel
									borderBottom={false}
								>
									{auditLog.batchOperationKey ? (
										<EntityLink
											to={`${OPERATE_BASE}/batch-operations/$batchOperationKey` as const}
											params={{batchOperationKey: auditLog.batchOperationKey}}
											aria-label={t('operate.operationsLog.entityLinks.viewBatchOperation', {
												key: auditLog.batchOperationKey,
											})}
											className="inline-flex items-center gap-1"
										>
											{t('operate.operationsLog.modal.viewBatchOperationDetails')}
											<ArrowRight aria-hidden="true" className="size-4 shrink-0" />
										</EntityLink>
									) : null}
								</Row>
							</dl>
						</section>
					) : null}
					{detailsData.property ? (
						<section>
							<SectionHeading>{t('operate.operationsLog.modal.detailsTitle')}</SectionHeading>
							<dl className="border-y border-border">
								<Row label={detailsData.property} borderBottom={false}>
									{detailsData.value}
								</Row>
							</dl>
						</section>
					) : null}
				</div>
			</SheetContent>
		</Sheet>
	);
};

export {OperationsLogDetailsModal};
export type {DetailsModalState};
