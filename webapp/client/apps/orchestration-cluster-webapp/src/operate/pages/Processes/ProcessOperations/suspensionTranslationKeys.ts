/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {SuspensionAction} from './useDefinitionSuspension';

const SUSPENSION_TRANSLATION_KEYS: Readonly<
	Record<SuspensionAction, {title: string; description: string; includeInstances: string; confirm: string}>
> = {
	suspend: {
		title: 'operate.processes.definitionSuspension.suspendTitle',
		description: 'operate.processes.definitionSuspension.suspendDescription',
		includeInstances: 'operate.processes.definitionSuspension.suspendInstances',
		confirm: 'operate.processes.definitionSuspension.suspend',
	},
	resume: {
		title: 'operate.processes.definitionSuspension.resumeTitle',
		description: 'operate.processes.definitionSuspension.resumeDescription',
		includeInstances: 'operate.processes.definitionSuspension.resumeInstances',
		confirm: 'operate.processes.definitionSuspension.resume',
	},
};

export {SUSPENSION_TRANSLATION_KEYS};
