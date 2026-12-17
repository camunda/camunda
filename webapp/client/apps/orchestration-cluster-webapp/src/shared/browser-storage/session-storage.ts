/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {z} from 'zod';
import {runtimeFeatureSchema} from '#/shared/runtime-feature';
import {systemConfigurationSchema} from '@camunda/camunda-api-zod-schemas/8.11';
import {createBrowserStorage} from './createBrowserStorage';

const {
	store: storeSessionState,
	get: getSessionState,
	clear: clearSessionState,
} = createBrowserStorage(sessionStorage, {
	clientConfig: systemConfigurationSchema,
	enabledFeatureFlags: z.array(z.unknown()).transform((flags) =>
		flags.flatMap((flag) => {
			const result = runtimeFeatureSchema.safeParse(flag);
			return result.success ? [result.data] : [];
		}),
	),
});

export {storeSessionState, getSessionState, clearSessionState};
