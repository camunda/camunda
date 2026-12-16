/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useState} from 'react';
import {useTranslation} from 'react-i18next';
import {useIsMutating, useMutation, useQuery, useQueryClient} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import {Badge, Link, Spinner, Tooltip, TooltipContent, TooltipTrigger} from '@camunda/design-system';
import {CirclePause} from '@camunda/design-system/icons';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {DrainingTag} from '#/operate/components/DrainingTag/shadcn.components/DrainingTag';
import {DangerButton} from '#/operate/shared/OperationItem/shadcn.components/DangerButton';
import {OperationItem} from '#/operate/shared/OperationItem/shadcn.components/OperationItem';
import {OperationItems} from '#/operate/shared/OperationItems/shadcn.components/OperationItems';
import {DeleteDefinitionModal} from '#/operate/shared/DeleteDefinitionModal/shadcn.components/DeleteDefinitionModal';
import {StructuredList} from '#/operate/shared/StructuredList/shadcn.components/StructuredList';
import {handleOperationError} from '#/operate/shared/utils/handleOperationError';
import {drainingProcessDefinitionsQuery} from '#/operate/pages/Dashboard/InstancesByProcess/instancesByProcess.queries';
import {request, type RequestError} from '#/shared/http/request';
import {endpoints} from '#/shared/http/endpoints';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {OPERATE_BASE} from '#/shared/operateBase';
import {ENABLE_PROCESS_DEFINITION_SUSPENSION} from '#/shared/feature-flags';
import {getProcessDefinitionName} from '../getProcessDefinitionName';
import {useDefinitionRunningInstancesCount} from '../ProcessOperations/useDefinitionRunningInstancesCount';
import {useDefinitionSuspension, type SuspensionAction} from '../ProcessOperations/useDefinitionSuspension';
import {SuspensionModal} from './SuspensionModal';

type Props = {
	definition: ProcessDefinition;
};

const ProcessOperations: React.FC<Props> = ({definition}) => {
	const {t} = useTranslation();
	const queryClient = useQueryClient();
	const navigate = useNavigate();
	const [isDeleteModalVisible, setIsDeleteModalVisible] = useState(false);
	const [suspensionAction, setSuspensionAction] = useState<SuspensionAction | null>(null);
	const name = getProcessDefinitionName(definition);
	const {changeSuspension, isPending: isSuspensionPending} = useDefinitionSuspension(
		definition,
		(batchOperationKey) =>
			void navigate({to: `${OPERATE_BASE}/batch-operations/$batchOperationKey` as const, params: {batchOperationKey}}),
	);

	const {data: runningInstancesCount} = useDefinitionRunningInstancesCount(definition.processDefinitionKey);

	const mutationKey = ['deleteProcessDefinition', definition.processDefinitionKey];
	const isDeletionPending = useIsMutating({mutationKey}) > 0;
	const isOperationPending = isDeletionPending || isSuspensionPending;

	const {mutate: deleteDefinition} = useMutation<void, RequestError>({
		mutationKey,
		mutationFn: async () => {
			const {error} = await request(endpoints.deleteResource(definition.processDefinitionKey, {deleteHistory: true}));

			if (error !== null) {
				throw error;
			}
		},
		onSuccess: () => {
			notificationsStore.displayNotification({
				kind: 'success',
				title: t('operate.processes.definitionDeletion.successTitle'),
				isDismissable: true,
			});
			void Promise.all([
				queryClient.invalidateQueries({queryKey: ['queryProcessDefinitions']}),
				queryClient.invalidateQueries({queryKey: ['operationsLogDefinitions']}),
				queryClient.invalidateQueries({queryKey: ['drainingProcessDefinitions']}),
			]);
		},
		onError: (error) => handleOperationError(error.response?.status),
	});

	const {data: draining} = useQuery(drainingProcessDefinitionsQuery());
	const isDeleted = definition.state === 'DELETED';
	const isSuspended = definition.state === 'SUSPENDED';
	const isDraining =
		!isDeleted && (definition.state === 'DRAINING' || !!draining?.byKey.has(definition.processDefinitionKey));
	const hasRunningInstances = (runningInstancesCount ?? 0) > 0;

	return (
		<>
			<div className="ml-auto flex shrink-0 items-center gap-2 pl-4">
				{isOperationPending && (
					<Spinner
						accessibleLabel={t(
							isDeletionPending
								? 'operate.processes.definitionDeletion.loadingMessage'
								: 'operate.processes.definitionSuspension.loadingMessage',
						)}
					/>
				)}
				{isDraining ? (
					<DrainingTag
						label={t('operate.dashboard.draining')}
						description={t('operate.dashboard.drainingDescriptionVersion')}
						align="left-top"
					/>
				) : (
					<>
						{isDeleted && (
							<Tooltip>
								<TooltipTrigger asChild>
									<Badge variant="danger" tabIndex={0}>
										{t('operate.processes.definitionDeletion.deleted')}
									</Badge>
								</TooltipTrigger>
								<TooltipContent side="left" align="start">
									{t('operate.processes.definitionDeletion.deletedDescription')}
								</TooltipContent>
							</Tooltip>
						)}
						{ENABLE_PROCESS_DEFINITION_SUSPENSION && isSuspended && (
							<Tooltip>
								<TooltipTrigger asChild>
									<Badge variant="warning" tabIndex={0}>
										<CirclePause data-icon="inline-start" aria-hidden="true" />
										{t('operate.processes.definitionSuspension.suspended')}
									</Badge>
								</TooltipTrigger>
								<TooltipContent side="left" align="start">
									{t('operate.processes.definitionSuspension.suspendedDescription')}
								</TooltipContent>
							</Tooltip>
						)}
						<OperationItems>
							{ENABLE_PROCESS_DEFINITION_SUSPENSION && !isDeleted && (
								<OperationItem
									type={isSuspended ? 'RESUME_PROCESS_INSTANCE' : 'SUSPEND_PROCESS_INSTANCE'}
									title={t(
										isSuspended
											? 'operate.processes.definitionSuspension.resumeButtonTitle'
											: 'operate.processes.definitionSuspension.suspendButtonTitle',
										{name, version: definition.version},
									)}
									disabled={isOperationPending}
									onClick={() => setSuspensionAction(isSuspended ? 'resume' : 'suspend')}
								/>
							)}
							<DangerButton
								type="DELETE"
								hasResponsiveLabel
								title={
									hasRunningInstances
										? t('operate.processes.definitionDeletion.runningInstances')
										: t(
												isDeleted
													? 'operate.processes.definitionDeletion.historyButtonTitle'
													: 'operate.processes.definitionDeletion.buttonTitle',
												{name, version: definition.version},
											)
								}
								disabled={isOperationPending || hasRunningInstances}
								onClick={() => setIsDeleteModalVisible(true)}
							/>
						</OperationItems>
					</>
				)}
			</div>
			<DeleteDefinitionModal
				key={`${definition.processDefinitionKey}-${isDeleted ? 'history' : 'definition'}`}
				isVisible={isDeleteModalVisible}
				title={t('operate.processes.definitionDeletion.title')}
				description={t(
					isDeleted
						? 'operate.processes.definitionDeletion.historyDescription'
						: 'operate.processes.definitionDeletion.description',
				)}
				confirmationText={t(
					isDeleted
						? 'operate.processes.definitionDeletion.historyConfirmation'
						: 'operate.processes.definitionDeletion.confirmation',
				)}
				warningTitle={t(
					isDeleted
						? 'operate.processes.definitionDeletion.historyWarningTitle'
						: 'operate.processes.definitionDeletion.warningTitle',
				)}
				warningContent={
					<div className="space-y-6">
						<ul className="list-disc pl-5">
							<li>{t('operate.processes.definitionDeletion.warningFinishedInstances')}</li>
							<li>{t('operate.processes.definitionDeletion.warningReferencedInstances')}</li>
							<li>{t('operate.processes.definitionDeletion.warningUserTasks')}</li>
						</ul>
						<Link
							href="https://docs.camunda.io/docs/components/operate/userguide/delete-resources/"
							target="_blank"
							rel="noreferrer"
							className="text-neutral-foreground-strong underline"
						>
							{t('operate.processes.definitionDeletion.documentation')}
						</Link>
					</div>
				}
				bodyContent={
					<StructuredList
						label={t('operate.processes.definitionDeletion.details')}
						headerColumns={[{cellContent: t('operate.processes.definitionDeletion.definition')}]}
						rows={[
							{
								key: definition.processDefinitionKey,
								columns: [
									{
										cellContent: t('operate.processes.definitionDeletion.definitionVersion', {
											name,
											version: definition.version,
										}),
									},
								],
							},
						]}
					/>
				}
				onClose={() => setIsDeleteModalVisible(false)}
				onDelete={() => {
					setIsDeleteModalVisible(false);
					deleteDefinition();
				}}
			/>
			{suspensionAction !== null && (
				<SuspensionModal
					action={suspensionAction}
					name={name}
					version={definition.version}
					onClose={() => setSuspensionAction(null)}
					onConfirm={(includeProcessInstances) => {
						setSuspensionAction(null);
						changeSuspension({action: suspensionAction, includeProcessInstances});
					}}
				/>
			)}
		</>
	);
};

export {ProcessOperations};
