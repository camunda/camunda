/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {useIsMutating, useMutation, useQueryClient} from '@tanstack/react-query';
import type {
	BatchOperation,
	ProcessDefinition,
	ResumeProcessDefinitionsResponseBody,
	SuspendProcessDefinitionsResponseBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {request, type RequestError} from '#/shared/http/request';
import {endpoints} from '#/shared/http/endpoints';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {handleOperationError} from '#/operate/shared/utils/handleOperationError';
import {getLatestActiveVersion} from '#/operate/pages/Processes/getLatestActiveVersion';
import {operationsLogDefinitionsQuery} from '#/operate/shared/queries/processDefinitions.queries';

const STATE_POLL_ATTEMPTS = 30;
const STATE_POLL_DELAY = 1000;
const BATCH_POLL_ATTEMPTS = 60;
const BATCH_POLL_DELAY = 5000;
const RUNNING_BATCH_OPERATION_STATES: BatchOperation['state'][] = ['CREATED', 'ACTIVE', 'SUSPENDED'];
const BATCH_OPERATION_QUERY_KEYS = [
	['processInstances'],
	['processDefinitionStatistics'],
	['batchOperations'],
	['batchOperationItems'],
];

type SuspensionAction = 'suspend' | 'resume';

type SuspensionResult = SuspendProcessDefinitionsResponseBody | ResumeProcessDefinitionsResponseBody;

type SuspensionOutcome = SuspensionResult['processDefinitions'][number]['outcome'];

type SuspensionVariables = {action: SuspensionAction; includeProcessInstances: boolean};

type SuspensionData = {
	result: SuspensionResult;
	isStateVisible: boolean;
	isStopped: boolean;
	versions: ProcessDefinition[] | undefined;
};

const RESULTING_STATE: Record<SuspensionOutcome, ProcessDefinition['state'] | undefined> = {
	SUSPENDED: 'SUSPENDED',
	ALREADY_SUSPENDED: 'SUSPENDED',
	RESUMED: 'ACTIVE',
	ALREADY_RESUMED: 'ACTIVE',
	DRAINING: undefined,
};

const EXPECTED_STATE: Record<SuspensionAction, ProcessDefinition['state']> = {
	suspend: 'SUSPENDED',
	resume: 'ACTIVE',
};

const SUCCESS_TITLE: Record<SuspensionAction, string> = {
	suspend: 'operate.processes.definitionSuspension.suspendSuccess',
	resume: 'operate.processes.definitionSuspension.resumeSuccess',
};

const UNCHANGED_TITLE: Record<SuspensionAction, string> = {
	suspend: 'operate.processes.definitionSuspension.alreadySuspended',
	resume: 'operate.processes.definitionSuspension.alreadyResumed',
};

function useDefinitionSuspension(
	definition: ProcessDefinition,
	onOpenBatchOperation: (batchOperationKey: string) => void,
) {
	const {t} = useTranslation();
	const queryClient = useQueryClient();
	const mutationKey = ['changeProcessDefinitionSuspension', definition.processDefinitionKey];
	const isPending = useIsMutating({mutationKey}) > 0;
	const [initialLifetime] = useState(() => new AbortController());
	const lifetime = useRef(initialLifetime);

	useEffect(() => {
		const controller = new AbortController();
		lifetime.current = controller;
		return () => controller.abort();
	}, []);

	const getLatestActiveSubtitle = (result: SuspensionResult, versions: ProcessDefinition[] | undefined) => {
		if (versions === undefined) {
			return undefined;
		}
		const resultingStates = new Map(
			result.processDefinitions.map(({processDefinitionKey, outcome}) => [
				processDefinitionKey,
				RESULTING_STATE[outcome],
			]),
		);
		const latestActiveVersion = getLatestActiveVersion(
			versions.map(({version, state, processDefinitionKey}) => ({
				version,
				state: resultingStates.get(processDefinitionKey) ?? state,
			})),
		);
		if (latestActiveVersion === undefined) {
			return t('operate.processes.definitionSuspension.noActiveVersion');
		}
		return t('operate.processes.definitionSuspension.latestActiveVersion', {version: latestActiveVersion});
	};

	const waitForVisibleState = async (expectedState: ProcessDefinition['state'], lifetimeSignal: AbortSignal) => {
		const {processDefinitionKey} = definition;
		const queryKey = ['processDefinitionSuspensionState', processDefinitionKey, expectedState] as const;
		if (lifetimeSignal.aborted) {
			return false;
		}
		const cancelPoll = () => void queryClient.cancelQueries({queryKey, exact: true});
		lifetimeSignal.addEventListener('abort', cancelPoll, {once: true});
		try {
			await queryClient.fetchQuery({
				queryKey,
				staleTime: 0,
				retry: (failureCount) => !lifetimeSignal.aborted && failureCount < STATE_POLL_ATTEMPTS,
				retryDelay: STATE_POLL_DELAY,
				queryFn: async ({signal}): Promise<ProcessDefinition> => {
					const {response, error} = await request(
						new Request(endpoints.getProcessDefinition({processDefinitionKey}), {signal}),
					);
					if (error !== null) {
						throw error;
					}
					const current: ProcessDefinition = await response.json();
					if (current.state !== expectedState) {
						throw new Error(`Process definition ${processDefinitionKey} is not ${expectedState} yet`);
					}
					return current;
				},
			});
			return true;
		} catch {
			return false;
		} finally {
			lifetimeSignal.removeEventListener('abort', cancelPoll);
			queryClient.removeQueries({queryKey, exact: true});
		}
	};

	const refreshBatchOperationResults = () =>
		Promise.all(BATCH_OPERATION_QUERY_KEYS.map((queryKey) => queryClient.invalidateQueries({queryKey})));

	const trackBatchOperation = async (
		batchOperationKey: string,
		processDefinitionKey: string,
		lifetimeSignal: AbortSignal,
	) => {
		const queryKey = ['processDefinitionSuspensionBatchOperation', batchOperationKey] as const;
		const cancelPoll = () => void queryClient.cancelQueries({queryKey, exact: true});
		lifetimeSignal.addEventListener('abort', cancelPoll, {once: true});
		void refreshBatchOperationResults();
		await queryClient
			.fetchQuery({
				queryKey,
				staleTime: 0,
				retry: (failureCount) => !lifetimeSignal.aborted && failureCount < BATCH_POLL_ATTEMPTS,
				retryDelay: BATCH_POLL_DELAY,
				queryFn: async ({signal}): Promise<BatchOperation> => {
					const {response, error} = await request(
						new Request(endpoints.getBatchOperation({batchOperationKey}), {signal}),
					);
					if (error !== null) {
						throw error;
					}
					const batchOperation: BatchOperation = await response.json();
					if (RUNNING_BATCH_OPERATION_STATES.includes(batchOperation.state)) {
						void queryClient.invalidateQueries({
							queryKey: ['processInstances', 'runningInstancesCount', processDefinitionKey],
						});
						throw new Error(`Batch operation ${batchOperationKey} is still running`);
					}
					return batchOperation;
				},
			})
			.catch(() => undefined);
		lifetimeSignal.removeEventListener('abort', cancelPoll);
		queryClient.removeQueries({queryKey, exact: true});
		if (!lifetimeSignal.aborted) {
			void refreshBatchOperationResults();
		}
	};

	const {mutate} = useMutation<SuspensionData, RequestError, SuspensionVariables>({
		mutationKey,
		mutationFn: async ({action, includeProcessInstances}) => {
			const body = {processDefinitionKey: definition.processDefinitionKey, includeProcessInstances};
			const {response, error} = await request(
				action === 'suspend' ? endpoints.suspendProcessDefinitions(body) : endpoints.resumeProcessDefinitions(body),
			);

			if (error !== null) {
				throw error;
			}

			const result: SuspensionResult = await response.json();
			const {signal} = lifetime.current;
			if (result.batchOperationKey !== null && !signal.aborted) {
				void trackBatchOperation(result.batchOperationKey, body.processDefinitionKey, signal);
			}
			const isStateVisible = await waitForVisibleState(EXPECTED_STATE[action], signal);
			await Promise.all([
				queryClient.invalidateQueries({queryKey: ['queryProcessDefinitions']}),
				queryClient.invalidateQueries({queryKey: ['operationsLogDefinitions']}),
			]);
			const versions =
				isStateVisible && !signal.aborted
					? await queryClient
							.fetchQuery(
								operationsLogDefinitionsQuery(
									{processDefinitionId: {$eq: definition.processDefinitionId}, tenantId: definition.tenantId},
									{requireComplete: true},
								),
							)
							.catch(() => undefined)
					: undefined;

			return {result, isStateVisible, isStopped: signal.aborted, versions};
		},
		onSuccess: ({result, isStateVisible, isStopped, versions}, {action}) => {
			if (isStopped) {
				return;
			}
			const {batchOperationKey} = result;
			const batchOperationAction =
				batchOperationKey === null
					? {}
					: {
							isActionable: true,
							actionButtonLabel: t('operate.processes.toolbar.details'),
							onActionButtonClick: () => onOpenBatchOperation(batchOperationKey),
						};
			if (!isStateVisible) {
				notificationsStore.displayNotification({
					kind: 'warning',
					title: t('operate.processes.definitionSuspension.notVisibleTitle', {version: definition.version}),
					subtitle: t('operate.processes.definitionSuspension.notVisibleSubtitle'),
					isDismissable: true,
					...batchOperationAction,
				});
				return;
			}
			const ownOutcome = result.processDefinitions.find(
				({processDefinitionKey}) => processDefinitionKey === definition.processDefinitionKey,
			)?.outcome;
			const isUnchanged = ownOutcome === 'ALREADY_SUSPENDED' || ownOutcome === 'ALREADY_RESUMED';
			notificationsStore.displayNotification({
				kind: 'success',
				title: t(isUnchanged ? UNCHANGED_TITLE[action] : SUCCESS_TITLE[action], {version: definition.version}),
				subtitle: getLatestActiveSubtitle(result, versions),
				isDismissable: true,
				...batchOperationAction,
			});
		},
		onError: (error) => handleOperationError(error.response?.status),
	});

	return {changeSuspension: mutate, isPending};
}

export {useDefinitionSuspension};
export type {SuspensionAction};
