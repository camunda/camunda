/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {HttpResponse} from 'msw';
import type {ProcessDefinition} from '@camunda/camunda-api-zod-schemas/8.11';
import {mockQueryProcessDefinitionsByFilterEndpoint} from '#/shared-test-modules/mock-handlers';
import {createQueryProcessDefinitionsResponse} from '#/shared-test-modules/api-mocks/process-definitions';

function processDefinitionsHandler(items: ProcessDefinition[]) {
	return mockQueryProcessDefinitionsByFilterEndpoint({
		getResponse: (filter) =>
			HttpResponse.json(createQueryProcessDefinitionsResponse({items: filter?.state === 'DRAINING' ? [] : items})),
	});
}

export {processDefinitionsHandler};
