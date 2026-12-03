/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {keepPreviousData, queryOptions, useQuery, useSuspenseQuery, type QueryClient} from '@tanstack/react-query';
import {getCaseProgress, getCaseVariableNames, getCurrentStage, parseCaseModel} from '@camunda/case-management-sdk';
import type {
	AuthenticatedCurrentUser,
	ElementInstance,
	ProcessInstance,
	QueryVariablesResponseBody,
	UserTask,
	Variable,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {TruncatedVariableError} from '#/shared/errors';
import {queries} from '#/shared/http/queries';
import {endpoints} from '#/shared/http/endpoints';
import {mapQueryError} from '#/shared/http/mapQueryError';
import {request, requestErrorSchema} from '#/shared/http/request';
import {
	getCaseAuditLogsRequestBody,
	getCaseCommentsRequestBody,
	getCaseElementInstancesRequestBody,
	getCaseUserTasksRequestBody,
	getCaseVariablesRequestBody,
	getDocumentVariablesRequestBody,
	getStageCaseVariablesRequestBody,
} from '#/tasklist/modules/case-details/getCaseRequestBodies';
import {extractVariablesFromFormSchema} from '#/tasklist/modules/form-js/extractVariablesFromFormSchema';
import {getSelectedVariablesRequestBody} from '#/tasklist/modules/task-details-form/getSelectedVariablesRequestBody';

const REFETCH_INTERVAL = 5000;

type CaseData = {
	currentUser: AuthenticatedCurrentUser;
	processInstance: ProcessInstance;
	xml: string;
	elementInstances: ElementInstance[];
	userTasks: UserTask[];
	/** The variables that the BPMN and the case form name, see getCaseVariableNames. */
	caseVariables: Variable[];
	/** The root-scope variables that hold document references. */
	documentVariables: Variable[];
};

type CaseRouteData = {
	caseFormSchema: string | null;
	variableNames: string[];
};

type CaseTaskData = {
	formSchema: string | null;
	variables: Variable[];
};

function isNotFoundError(error: unknown): boolean {
	const result = requestErrorSchema.safeParse(error);
	return result.success && result.data.response?.status === 404;
}

async function returnNullIfNotFound<T>(promise: Promise<T>): Promise<T | null> {
	try {
		return await promise;
	} catch (error) {
		if (isNotFoundError(error)) {
			return null;
		}

		throw error;
	}
}

/**
 * Case data lives in the root scope, but a running stage can shadow it with an input mapping (CASE_DATA.md).
 * So the case reads its variables as the running stage sees them, and from the root scope otherwise.
 */
function getCaseVariablesQuery({
	processInstance,
	xml,
	elementInstances,
	variableNames,
}: {
	processInstance: ProcessInstance;
	xml: string;
	elementInstances: ElementInstance[];
	variableNames: string[];
}) {
	const model = parseCaseModel(xml, processInstance.processDefinitionId);
	const stageKey =
		getCurrentStage(getCaseProgress(model, elementInstances, processInstance.state))?.elementInstanceKey ?? null;

	return queryOptions({
		// The "queryVariables" prefix lets a case action refresh these variables with the other variable searches.
		queryKey: ['queryVariables', 'case', stageKey ?? processInstance.processInstanceKey, [...variableNames].sort()],
		queryFn: async (): Promise<QueryVariablesResponseBody> => {
			const {response, error} = await request(
				stageKey === null
					? endpoints.queryVariables(getCaseVariablesRequestBody(processInstance.processInstanceKey, variableNames), {
							truncateValues: false,
						})
					: endpoints.queryElementInstanceEffectiveVariables(
							{elementInstanceKey: stageKey, truncateValues: false},
							getStageCaseVariablesRequestBody(variableNames),
						),
			);
			if (error !== null) {
				throw mapQueryError(error);
			}
			return response.json();
		},
	});
}

/**
 * Prefetches the data that every route of a case reads, and derives the variable names to request from
 * the BPMN and the case form. Returns `null` when the case does not exist.
 */
async function loadCaseData(queryClient: QueryClient, processInstanceKey: string): Promise<CaseRouteData | null> {
	const processInstance = await returnNullIfNotFound(queryClient.query(queries.getProcessInstance(processInstanceKey)));

	if (processInstance === null) {
		return null;
	}

	const xml = await queryClient.query(queries.getProcessDefinitionXml(processInstance.processDefinitionKey));
	const model = parseCaseModel(xml, processInstance.processDefinitionId);
	const caseFormSchema = await loadCaseForm(
		queryClient,
		model.caseMarker?.caseFormId ?? null,
		processInstance.tenantId,
	);
	const variableNames = [
		...new Set([
			...getCaseVariableNames(model),
			...(caseFormSchema === null ? [] : extractVariablesFromFormSchema(caseFormSchema)),
		]),
	];

	const [elementInstances] = await Promise.all([
		queryClient.query(queries.queryElementInstances(getCaseElementInstancesRequestBody(processInstanceKey))),
		queryClient.query(queries.getCurrentUser()),
		queryClient.query(queries.queryUserTasksPage(getCaseUserTasksRequestBody(processInstanceKey))),
		queryClient.query(
			queries.queryVariables(getDocumentVariablesRequestBody(processInstanceKey), {truncateValues: false}),
		),
	]);

	await queryClient.query(
		getCaseVariablesQuery({processInstance, xml, elementInstances: elementInstances.items, variableNames}),
	);

	return {caseFormSchema, variableNames};
}

/** Reads the case data that the loader prefetched, and keeps it fresh. */
function useCaseData(processInstanceKey: string, variableNames: string[]): CaseData {
	const {data: currentUser} = useSuspenseQuery(queries.getCurrentUser());
	const {data: processInstance} = useSuspenseQuery({
		...queries.getProcessInstance(processInstanceKey),
		refetchInterval: REFETCH_INTERVAL,
	});
	const {data: xml} = useSuspenseQuery(queries.getProcessDefinitionXml(processInstance.processDefinitionKey));
	const {data: elementInstances} = useSuspenseQuery({
		...queries.queryElementInstances(getCaseElementInstancesRequestBody(processInstanceKey)),
		refetchInterval: REFETCH_INTERVAL,
	});
	const {data: userTasks} = useSuspenseQuery({
		...queries.queryUserTasksPage(getCaseUserTasksRequestBody(processInstanceKey)),
		refetchInterval: REFETCH_INTERVAL,
	});
	// The query changes with the running stage; the previous variables stay until the new ones arrive.
	const {data: caseVariables} = useQuery({
		...getCaseVariablesQuery({processInstance, xml, elementInstances: elementInstances.items, variableNames}),
		refetchInterval: REFETCH_INTERVAL,
		placeholderData: keepPreviousData,
		throwOnError: true,
	});
	const {data: documentVariables} = useSuspenseQuery({
		...queries.queryVariables(getDocumentVariablesRequestBody(processInstanceKey), {truncateValues: false}),
		refetchInterval: REFETCH_INTERVAL,
	});

	return {
		currentUser,
		processInstance,
		xml,
		elementInstances: elementInstances.items,
		userTasks: userTasks.items,
		caseVariables: caseVariables?.items ?? [],
		documentVariables: documentVariables.items,
	};
}

/**
 * Reads the latest audit log entries of the case. A failed or slow audit log search does not hold the case page:
 * the activity card shows the state of the search.
 */
function useCaseAuditLogs(processInstanceKey: string) {
	return useQuery({
		...queries.queryAuditLogs(getCaseAuditLogsRequestBody(processInstanceKey)),
		refetchInterval: REFETCH_INTERVAL,
		placeholderData: keepPreviousData,
	});
}

/**
 * Reads the latest comments of the case. Like the audit log, the comment search does not hold the case page:
 * the comments card shows the state of the search.
 */
function useCaseComments(processInstanceKey: string) {
	return useQuery({
		...queries.queryProcessInstanceComments(processInstanceKey, getCaseCommentsRequestBody()),
		refetchInterval: REFETCH_INTERVAL,
		placeholderData: keepPreviousData,
	});
}

/** Loads the form of a task and its variables. Returns `null` when the task does not exist. */
async function loadCaseTask(queryClient: QueryClient, userTaskKey: string): Promise<CaseTaskData | null> {
	const task = await returnNullIfNotFound(queryClient.query(queries.getUserTask(userTaskKey)));

	if (task === null) {
		return null;
	}

	if (task.formKey === null || task.formKey === undefined) {
		return {formSchema: null, variables: []};
	}

	const form = await queryClient.query(queries.getUserTaskForm(userTaskKey));
	const variableNames = extractVariablesFromFormSchema(form.schema);

	if (variableNames.length === 0) {
		return {formSchema: form.schema, variables: []};
	}

	// prototype: NEXT_WORK.md reads these variables from primary storage; that option does not exist yet.
	const {items} = await queryClient.query(
		queries.queryVariablesByUserTask(userTaskKey, getSelectedVariablesRequestBody(variableNames), {
			truncateValues: false,
		}),
	);

	if (items.some(({isTruncated}) => isTruncated)) {
		throw new TruncatedVariableError();
	}

	return {formSchema: form.schema, variables: items};
}

/** Loads the case form that the case marker names. Returns `null` without a case form. */
async function loadCaseForm(
	queryClient: QueryClient,
	caseFormId: string | null,
	tenantId: string,
): Promise<string | null> {
	if (caseFormId === null) {
		return null;
	}

	const form = await returnNullIfNotFound(
		queryClient.query(queries.getLatestFormByFormId({formId: caseFormId, tenantId})),
	);

	return form?.schema ?? null;
}

export {loadCaseData, loadCaseTask, useCaseAuditLogs, useCaseComments, useCaseData};
export type {CaseData};
