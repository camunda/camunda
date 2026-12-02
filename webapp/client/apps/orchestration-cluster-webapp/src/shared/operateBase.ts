/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

const OPERATE_DASHBOARD_BASE = '/operate' as const;

const OPERATE_DECISIONS_BASE = '/operate/decisions' as const;

const OPERATE_PROCESSES_BASE = '/operate/processes' as const;

const OPERATE_BATCH_OPERATIONS_BASE = '/operate/batch-operations' as const;

const OPERATE_OPERATIONS_LOG_BASE = '/operate/operations-log' as const;

export {
	OPERATE_BATCH_OPERATIONS_BASE,
	OPERATE_DASHBOARD_BASE,
	OPERATE_DECISIONS_BASE,
	OPERATE_OPERATIONS_LOG_BASE,
	OPERATE_PROCESSES_BASE,
};
