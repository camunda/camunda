/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import type {ProcessInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {CALL_ACTIVITY_BPMN_XML} from './api-mocks/process-definition-xmls';
import {createProcessDefinitionStatistic} from './api-mocks/process-definition-statistics';
import {createElementInstance, createQueryElementInstancesResponse} from './api-mocks/element-instances';
import {createQueryProcessInstancesResponse} from './api-mocks/process-instances';
import {createIncident} from './api-mocks/incidents';
import {createPaginatedResponse} from './api-mocks/shared';
import {
	mockGetProcessDefinitionXmlEndpoint,
	mockGetProcessInstanceEndpoint,
	mockGetProcessInstanceStatisticsEndpoint,
	mockQueryElementInstancesEndpoint,
	mockQueryProcessInstanceIncidentsEndpoint,
	mockQueryProcessInstancesEndpoint,
} from './mock-handlers';

function callActivityDiagramHandlers() {
	return [
		mockGetProcessDefinitionXmlEndpoint({successResponse: HttpResponse.text(CALL_ACTIVITY_BPMN_XML)}),
		mockGetProcessInstanceStatisticsEndpoint({
			successResponse: HttpResponse.json({
				items: [createProcessDefinitionStatistic({elementId: 'call-activity', active: 1})],
			}),
		}),
	];
}

function calledInstanceWithIncidentHandlers(parent: ProcessInstance, child: ProcessInstance, errorMessage: string) {
	return [
		mockGetProcessInstanceEndpoint({successResponse: HttpResponse.json(child)}),
		mockQueryElementInstancesEndpoint({
			successResponse: HttpResponse.json(
				createQueryElementInstancesResponse([
					createElementInstance({
						elementId: 'call-activity',
						type: 'CALL_ACTIVITY',
						processInstanceKey: parent.processInstanceKey,
					}),
				]),
			),
		}),
		mockQueryProcessInstancesEndpoint({
			successResponse: HttpResponse.json(createQueryProcessInstancesResponse({items: [child]})),
		}),
		mockQueryProcessInstanceIncidentsEndpoint({
			successResponse: HttpResponse.json(
				createPaginatedResponse({
					items: [createIncident({processInstanceKey: child.processInstanceKey, errorMessage})],
					page: {totalItems: 1, startCursor: null, endCursor: null, hasMoreTotalItems: false},
				}),
			),
		}),
	];
}

export {callActivityDiagramHandlers, calledInstanceWithIncidentHandlers};
