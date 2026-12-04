/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

const ENABLE_PROCESS_MIGRATION = true;
const ENABLE_PROCESS_INSTANCE_MODIFICATION = true;
const ENABLE_CASE_MANAGEMENT = import.meta.env.VITE_ENABLE_CASE_MANAGEMENT === 'true';
const ENABLE_VARIABLE_HISTORY = import.meta.env.VITE_ENABLE_VARIABLE_HISTORY !== 'false';

export {
	ENABLE_PROCESS_MIGRATION,
	ENABLE_PROCESS_INSTANCE_MODIFICATION,
	ENABLE_CASE_MANAGEMENT,
	ENABLE_VARIABLE_HISTORY,
};
