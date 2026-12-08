/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {querySortOrderSchema, type ProcessInstance, type QuerySortOrder} from '@camunda/camunda-api-zod-schemas/8.11';
import {z} from 'zod';

const processInstanceSelectionSchema = z.object({
	elementId: z.coerce.string().optional(),
	elementInstanceKey: z.coerce.string().optional(),
	isMultiInstanceBody: z.boolean().optional(),
	isPlaceholder: z.boolean().optional(),
	anchorElementId: z.coerce.string().optional(),
});

const elementStatusSchema = z.enum(['active', 'incidents']);

const processInstanceSearchSchema = processInstanceSelectionSchema
	.extend({
		tenantId: z.coerce.string().optional(),
		elementSearch: z.coerce.string().optional(),
		elementStatus: elementStatusSchema.optional().catch(undefined),
		variableHistory: z.coerce.string().optional(),
		variableHistorySort: querySortOrderSchema.unwrap().optional().catch(undefined),
		variableHistoryElementId: z.coerce.string().optional(),
		variableHistoryElementInstanceKey: z.coerce.string().optional(),
	})
	.loose();

type ProcessInstanceSearch = z.infer<typeof processInstanceSearchSchema>;
type ProcessInstanceSelection = z.infer<typeof processInstanceSelectionSchema>;
type ElementStatusFilter = z.infer<typeof elementStatusSchema>;
type ProcessInstanceTab = 'details' | 'incidents' | 'variables';
type ProcessInstanceTabPath =
	| '/operate/processes/$processInstanceId/details'
	| '/operate/processes/$processInstanceId/incidents'
	| '/operate/processes/$processInstanceId/variables';

type GetDefaultProcessInstanceTabOptions = {
	isProcessLevelWaiting?: boolean;
};

function validateProcessInstanceRouteSearch(
	search: z.input<typeof processInstanceSelectionSchema> & {
		tenantId?: string;
		elementSearch?: string;
		elementStatus?: string;
		variableHistory?: string;
		variableHistorySort?: string;
		variableHistoryElementId?: string;
		variableHistoryElementInstanceKey?: string;
	},
): ProcessInstanceSelection & {
	tenantId?: string;
	elementSearch?: string;
	elementStatus?: ElementStatusFilter;
	variableHistory?: string;
	variableHistorySort?: QuerySortOrder;
	variableHistoryElementId?: string;
	variableHistoryElementInstanceKey?: string;
} {
	return processInstanceSearchSchema.parse(search);
}

function hasProcessInstanceSelection({elementId, elementInstanceKey}: ProcessInstanceSelection): boolean {
	return Boolean(elementId || elementInstanceKey);
}

function getProcessInstanceSelection(search: ProcessInstanceSearch): ProcessInstanceSelection {
	const {elementId, elementInstanceKey, isMultiInstanceBody, isPlaceholder, anchorElementId} = search;
	return {elementId, elementInstanceKey, isMultiInstanceBody, isPlaceholder, anchorElementId};
}

function getDefaultProcessInstanceTab(
	processInstance: Pick<ProcessInstance, 'hasIncident'>,
	selection: ProcessInstanceSelection,
	options: GetDefaultProcessInstanceTabOptions = {},
): ProcessInstanceTab {
	if (processInstance.hasIncident) {
		return 'incidents';
	}

	return hasProcessInstanceSelection(selection) || options.isProcessLevelWaiting === true ? 'details' : 'variables';
}

function getProcessInstanceTabPath(tab: ProcessInstanceTab): ProcessInstanceTabPath {
	switch (tab) {
		case 'details':
			return '/operate/processes/$processInstanceId/details';
		case 'incidents':
			return '/operate/processes/$processInstanceId/incidents';
		case 'variables':
		default:
			return '/operate/processes/$processInstanceId/variables';
	}
}

export {
	processInstanceSearchSchema,
	validateProcessInstanceRouteSearch,
	hasProcessInstanceSelection,
	getProcessInstanceSelection,
	getDefaultProcessInstanceTab,
	getProcessInstanceTabPath,
};
export type {ProcessInstanceSearch, ProcessInstanceSelection, ElementStatusFilter};
