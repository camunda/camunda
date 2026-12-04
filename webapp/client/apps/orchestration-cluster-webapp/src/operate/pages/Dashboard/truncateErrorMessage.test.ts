/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import {truncateErrorMessage} from './truncateErrorMessage';

describe('truncateErrorMessage', () => {
	it('should keep messages of up to 100 characters unchanged', () => {
		const message = 'a'.repeat(100);

		expect(truncateErrorMessage(message)).toBe(message);
	});

	it('should cut at the last space within 100 characters without omission', () => {
		const message = `${'word '.repeat(25)}tail that exceeds the limit`;

		expect(truncateErrorMessage(message)).toBe('word '.repeat(19) + 'word');
	});

	it('should hard-cut at 100 characters when there is no space', () => {
		expect(truncateErrorMessage('a'.repeat(150))).toBe('a'.repeat(100));
	});
});
