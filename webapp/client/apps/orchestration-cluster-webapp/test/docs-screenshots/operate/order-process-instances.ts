/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createProcessInstance} from '#/shared-test-modules/api-mocks/process-instances';

const ORDER_PROCESS_INSTANCES = Array.from({length: 20}, (_, index) =>
	createProcessInstance({
		processInstanceKey: `22517998139543${index.toString().padStart(2, '0')}`,
		processDefinitionKey: '2251799813687188',
		processDefinitionId: 'orderProcess',
		processDefinitionName: 'Order process',
		processDefinitionVersion: 1,
		startDate: '2023-09-29T14:12:11.684+0000',
	}),
);

export {ORDER_PROCESS_INSTANCES};
