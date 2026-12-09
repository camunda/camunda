/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import {getDesignSystemOperatePath} from './getDesignSystemOperatePath';

describe('getDesignSystemOperatePath', () => {
	it.for([
		['/operate', '/operate-preview'],
		['/operate/', '/operate-preview'],
		['/operate/processes', '/operate-preview/processes'],
		['/operate/processes/2251799813685281/incidents', '/operate-preview/processes/2251799813685281/incidents'],
		['/operate/processes/2251799813685281/instance-history', '/operate-preview/processes/2251799813685281/history'],
		['/operate/processes/2251799813685281/instance-history/', '/operate-preview/processes/2251799813685281/history'],
		['/operate/processes/2251799813685281/custom-tab', '/operate-preview/processes/2251799813685281'],
		['/operate/processes/filters/variables', '/operate-preview/processes/filters/variables'],
		['/operate/batch-operations', '/operate-preview/batch-operations'],
	])('should map %s to %s', ([pathname, expected]) => {
		expect(getDesignSystemOperatePath(pathname!)).toBe(expected);
	});

	it.for(['/operate/instances', '/operate/instances/2251799813685281', '/operate-preview/processes', '/tasklist'])(
		'should leave %s to its own handling',
		(pathname) => {
			expect(getDesignSystemOperatePath(pathname)).toBeNull();
		},
	);
});
