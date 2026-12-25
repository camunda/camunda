/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createProcessDefinition} from '#/shared-test-modules/api-mocks/process-definitions';

const ORDER_PROCESS_DEFINITIONS = [
	createProcessDefinition({
		processDefinitionKey: '2251799813686115',
		processDefinitionId: 'orderProcess',
		name: 'Order process',
		version: 2,
		resourceName: undefined,
	}),
	createProcessDefinition({
		processDefinitionKey: '2251799813686114',
		processDefinitionId: 'orderProcess',
		name: 'Order process',
		version: 1,
		resourceName: undefined,
	}),
];

export {ORDER_PROCESS_DEFINITIONS};
