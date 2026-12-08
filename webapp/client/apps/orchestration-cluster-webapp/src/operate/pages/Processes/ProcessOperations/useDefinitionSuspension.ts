/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useEffectEvent, useRef, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {QueryObserver, skipToken, useIsMutating, useMutation, useQuery, useQueryClient} from '@tanstack/react-query';
import type {
	ProcessDefinition,
	ResumeProcessDefinitionsResponseBody,
	SuspendProcessDefinitionsResponseBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {request, type RequestError} from '#/shared/http/request';
import {endpoints} from '#/shared/http/endpoints';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {handleOperationError} from '#/operate/shared/utils/handleOperationError';
import {getBatchOperationOptions} from '#/operate/pages/BatchOperation/batchOperation.queries';
import {getLatestActiveVersion} from '#/operate/pages/Processes/getLatestActiveVersion';
import {
	operationsLogDefinitionsQuery,
	selectedDefinitionsQuery,
} from '#/operate/shared/queries/processDefinitions.queries';

const STATE_POLL_ATTEMPTS = 30;
const STATE_POLL_DELAY = 1000;
const BATCH_POLL_DELAY = 5000;
const BATCH_READ_RETRIES = 60;
const PENDING_BATCHES_KEY = ['processDefinitionSuspensionPendingBatches'] as const;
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
type PendingBatch = {batchOperationKey: string; processDefinitionKey: string};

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
	const {data: pendingBatches} = useQuery({
		queryKey: PENDING_BATCHES_KEY,
		queryFn: skipToken,
		initialData: (): PendingBatch[] => [],
		gcTime: Infinity,
		select: (batches) => batches.filter((batch) => batch.processDefinitionKey === definition.processDefinitionKey),
	});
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

	const refreshDefinitions = () =>
		Promise.all([
			queryClient.invalidateQueries({queryKey: ['queryProcessDefinitions']}),
			queryClient.invalidateQueries({queryKey: ['operationsLogDefinitions']}),
		]);

	const waitForVisibleState = async (expectedState: ProcessDefinition['state'], lifetimeSignal: AbortSignal) => {
		const {processDefinitionKey} = definition;
		const queryKey = ['processDefinitionSuspensionState', processDefinitionKey, expectedState] as const;
		if (lifetimeSignal.aborted) {
			return false;
		}
		const cancelPoll = () => void queryClient.cancelQueries({queryKey, exact: true});
		lifetimeSignal.addEventListener('abort', cancelPoll, {once: true});
		const selection = {
			queryKey: selectedDefinitionsQuery(definition.processDefinitionId).queryKey,
			type: 'active',
		} as const;
		const activeSelections = () => queryClient.getQueriesData<ProcessDefinition[]>(selection);
		const selectedVersion = (items: ProcessDefinition[] | undefined) =>
			items?.find((item) => item.processDefinitionKey === processDefinitionKey);
		const displayed = new Set(
			activeSelections()
				.filter(([, items]) => selectedVersion(items))
				.map(([key]) => key),
		);
		const laggingSelections = () =>
			activeSelections().filter(([key, items]) => {
				const selected = selectedVersion(items);
				return (displayed.has(key) || selected !== undefined) && selected?.state !== expectedState;
			});
		let isDetailConfirmed = false;
		try {
			await queryClient.fetchQuery({
				queryKey,
				staleTime: 0,
				retry: (failureCount) => !lifetimeSignal.aborted && failureCount < STATE_POLL_ATTEMPTS,
				retryDelay: STATE_POLL_DELAY,
				queryFn: async ({signal}) => {
					if (!isDetailConfirmed) {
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
						isDetailConfirmed = true;
						await refreshDefinitions();
					} else {
						await Promise.all(
							laggingSelections().map(([key]) =>
								queryClient.refetchQueries(
									{queryKey: key, exact: true, type: 'active'},
									{throwOnError: true, cancelRefetch: false},
								),
							),
						);
					}
					signal.throwIfAborted();
					if (laggingSelections().length > 0) {
						throw new Error(`Process definition search does not show ${processDefinitionKey} as ${expectedState} yet`);
					}
					return expectedState;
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

	const batchDetailsAction = (batchOperationKey: string | null) =>
		batchOperationKey === null
			? {}
			: {
					isActionable: true,
					actionButtonLabel: t('operate.processes.toolbar.details'),
					onActionButtonClick: () => onOpenBatchOperation(batchOperationKey),
				};

	const observeBatch = useEffectEvent(({batchOperationKey, processDefinitionKey}: PendingBatch) => {
		const observer = new QueryObserver(queryClient, {
			...getBatchOperationOptions(batchOperationKey),
			refetchInterval: BATCH_POLL_DELAY,
			retry: BATCH_READ_RETRIES,
			retryDelay: BATCH_POLL_DELAY,
		});
		return observer.subscribe((result) => {
			if (result.fetchStatus !== 'idle') {
				return;
			}
			if (result.isSuccess && result.data.endDate === null) {
				void queryClient.invalidateQueries({
					queryKey: ['processInstances', 'runningInstancesCount', processDefinitionKey],
				});
				return;
			}
			observer.destroy();
			queryClient.setQueryData<PendingBatch[]>(PENDING_BATCHES_KEY, (batches) =>
				batches?.filter((batch) => batch.batchOperationKey !== batchOperationKey),
			);
			void refreshBatchOperationResults();
			if (result.isError) {
				notificationsStore.displayNotification({
					kind: 'warning',
					title: t('operate.batchOperation.actions.convergenceUnknownTitle'),
					subtitle: t('operate.batchOperation.actions.convergenceUnknownSubtitle'),
					isDismissable: true,
					autoRemove: false,
					...batchDetailsAction(batchOperationKey),
				});
			}
		});
	});

	useEffect(() => {
		if (!pendingBatches?.length) {
			return;
		}
		const unsubscribe = pendingBatches.map((batch) => observeBatch(batch));
		return () => unsubscribe.forEach((stop) => stop());
	}, [pendingBatches]);

	const {mutate} = useMutation<SuspensionData, RequestError, SuspensionVariables>({
		mutationKey,
		mutationFn: async ({action, includeProcessInstances}) => {
			const {signal} = lifetime.current;
			const body = {processDefinitionKey: definition.processDefinitionKey, includeProcessInstances};
			const {response, error} = await request(
				action === 'suspend' ? endpoints.suspendProcessDefinitions(body) : endpoints.resumeProcessDefinitions(body),
			);

			if (error !== null) {
				throw error;
			}

			const result: SuspensionResult = await response.json();
			const {batchOperationKey} = result;
			if (batchOperationKey !== null) {
				void refreshBatchOperationResults();
				queryClient.setQueryData<PendingBatch[]>(PENDING_BATCHES_KEY, (batches) =>
					batches?.concat({batchOperationKey, processDefinitionKey: body.processDefinitionKey}),
				);
			}
			const isStateVisible = await waitForVisibleState(EXPECTED_STATE[action], signal);
			if (!isStateVisible) {
				await refreshDefinitions();
			}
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
			const batchOperationAction = batchDetailsAction(result.batchOperationKey);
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
