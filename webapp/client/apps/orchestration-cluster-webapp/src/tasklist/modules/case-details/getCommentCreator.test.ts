/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect} from 'vitest';
import type {TFunction} from 'i18next';
import type {ProcessInstanceComment} from '@camunda/camunda-api-zod-schemas/8.11';
import {it} from '#/vitest-modules/test-extend';
import {getCommentCreator} from './getCommentCreator';

const t = ((key: string, options?: Record<string, unknown>) =>
	options === undefined ? key : `${key} ${JSON.stringify(options)}`) as unknown as TFunction;

function createComment(creator: Pick<ProcessInstanceComment, 'creatorId' | 'creatorType'>): ProcessInstanceComment {
	return {
		commentKey: '1',
		processInstanceKey: '100',
		processDefinitionKey: '10',
		processDefinitionId: 'loanApplication',
		tenantId: '<default>',
		content: 'Checked the documents',
		creationDate: '2026-12-03T10:00:00.000Z',
		...creator,
	};
}

describe('getCommentCreator', () => {
	it('shows the user who wrote the comment', () => {
		expect(getCommentCreator(t, createComment({creatorId: 'demo', creatorType: 'USER'}))).toBe('demo');
	});

	it('marks a client as such', () => {
		expect(getCommentCreator(t, createComment({creatorId: 'worker', creatorType: 'CLIENT'}))).toBe(
			'tasklist.caseCommentsClientCreator {"clientId":"worker"}',
		);
	});

	it('falls back to an unknown creator', () => {
		expect(getCommentCreator(t, createComment({creatorId: null, creatorType: null}))).toBe(
			'tasklist.caseCommentsUnknownCreator',
		);
	});
});
