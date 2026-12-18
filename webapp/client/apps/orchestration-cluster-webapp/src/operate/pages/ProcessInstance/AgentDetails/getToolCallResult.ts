/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {AgentInstanceMessageContent} from '@camunda/camunda-api-zod-schemas/8.11';

type ToolCallResult = {
	value: string;
	language: 'markdown' | 'json';
	preview: string;
};

function getToolCallResult(content: AgentInstanceMessageContent[]): ToolCallResult | null {
	const values = content.flatMap((item) => {
		switch (item.contentType) {
			case 'TEXT':
				return [item.text];
			case 'OBJECT':
				return [item.object];
			default:
				return [];
		}
	});
	const [first] = values;

	if (first === undefined) {
		return null;
	}

	if (values.length > 1) {
		return {value: JSON.stringify(values, null, 2), language: 'json', preview: JSON.stringify(values)};
	}

	return typeof first === 'string'
		? {value: first, language: 'markdown', preview: first}
		: {value: JSON.stringify(first, null, 2), language: 'json', preview: JSON.stringify(first)};
}

export {getToolCallResult};
