/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import type {AgentInstanceMessageContent} from '@camunda/camunda-api-zod-schemas/8.11';
import {createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {getToolCallResult} from './getToolCallResult';

const DOCUMENT: AgentInstanceMessageContent = {
	contentType: 'DOCUMENT',
	documentReference: createDocumentReference(),
};

describe('getToolCallResult', () => {
	it('should return null without text and JSON blocks', () => {
		expect(getToolCallResult([])).toBeNull();
		expect(getToolCallResult([DOCUMENT])).toBeNull();
	});

	it('should return a text block as markdown', () => {
		expect(getToolCallResult([DOCUMENT, {contentType: 'TEXT', text: 'Sunny'}])).toEqual({
			value: 'Sunny',
			language: 'markdown',
			preview: 'Sunny',
		});
	});

	it('should return a JSON block as formatted JSON', () => {
		expect(getToolCallResult([{contentType: 'OBJECT', object: {temperature: 24}}, DOCUMENT])).toEqual({
			value: '{\n  "temperature": 24\n}',
			language: 'json',
			preview: '{"temperature":24}',
		});
	});

	it('should return several text and JSON blocks as a JSON array in their order without the documents', () => {
		const result = getToolCallResult([
			{contentType: 'TEXT', text: 'Sunny'},
			DOCUMENT,
			{contentType: 'OBJECT', object: {temperature: 24}},
			{contentType: 'TEXT', text: 'Windy'},
		]);

		expect(result?.language).toBe('json');
		expect(JSON.parse(result?.value ?? '')).toEqual(['Sunny', {temperature: 24}, 'Windy']);
		expect(result?.preview).toBe('["Sunny",{"temperature":24},"Windy"]');
	});
});
