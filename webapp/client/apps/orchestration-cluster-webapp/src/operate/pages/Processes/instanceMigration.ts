/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {linkOptions} from '@tanstack/react-router';
import type {z} from 'zod';
import {
	processInstanceSchema,
	type ProcessDefinition,
	type ProcessInstance,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {getMigrationFilter, getMigrationStatisticsFilter, type MigrationScope} from './getMigrationFilter';
import type {ProcessesSearch} from './processesFilter';

const instanceMigrationSchema = processInstanceSchema.pick({
	processInstanceKey: true,
	processDefinitionKey: true,
	processDefinitionId: true,
	processDefinitionName: true,
	processDefinitionVersion: true,
	processDefinitionVersionTag: true,
	tenantId: true,
});

type InstanceMigrationHandoff = z.infer<typeof instanceMigrationSchema>;

function getSourceSearch({processDefinitionId, processDefinitionVersion, tenantId}: InstanceMigrationHandoff) {
	return {
		active: true,
		incidents: true,
		suspended: true,
		completed: false,
		canceled: false,
		process: processDefinitionId,
		version: processDefinitionVersion,
		tenantId: getClientConfig().deployment.isMultiTenancyEnabled ? tenantId : undefined,
	} satisfies ProcessesSearch;
}

function getInstanceMigrationLocation(processInstance: ProcessInstance) {
	const handoff = instanceMigrationSchema.parse(processInstance);
	return linkOptions({
		to: '/operate-carbon/processes',
		search: getSourceSearch(handoff),
		state: {operateInstanceMigration: handoff},
	});
}

function getPreviewInstanceMigrationLocation(processInstance: ProcessInstance) {
	const handoff = instanceMigrationSchema.parse(processInstance);
	return linkOptions({
		to: OPERATE_PROCESSES_BASE,
		search: getSourceSearch(handoff),
		state: {operateInstanceMigration: handoff},
	});
}

function getInstanceMigration(state: unknown): {source: ProcessDefinition; scope: MigrationScope} | null {
	const result = instanceMigrationSchema.safeParse(state);
	if (!result.success) {
		return null;
	}
	const instance = result.data;
	const source: ProcessDefinition = {
		processDefinitionKey: instance.processDefinitionKey,
		processDefinitionId: instance.processDefinitionId,
		name: instance.processDefinitionName,
		version: instance.processDefinitionVersion,
		versionTag: instance.processDefinitionVersionTag,
		tenantId: instance.tenantId,
		resourceName: 'unknown',
		hasStartForm: false,
		state: 'ACTIVE',
	};
	const selection = {search: getSourceSearch(instance), includeIds: [instance.processInstanceKey], excludeIds: []};
	const filter = getMigrationFilter({...selection, processDefinitionKey: source.processDefinitionKey});

	return filter === null
		? null
		: {
				source,
				scope: {
					filter,
					statisticsFilter: getMigrationStatisticsFilter(selection),
					selectedCount: 1,
					isCountTruncated: false,
				},
			};
}

export {getInstanceMigration, getInstanceMigrationLocation, getPreviewInstanceMigrationLocation};
