/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_BASE} from '#/shared/operateBase';

const LEGACY_INSTANCES_PATH = /^\/operate\/instances(\/|$)/;

const LEGACY_INSTANCE_HISTORY_SUFFIX = /\/instance-history\/?$/;

const PROCESS_INSTANCE_PATH = /^\/operate\/processes\/(?!filters\/)([^/]+)\/([^/]+)/;
const PROCESS_INSTANCE_TABS = new Set([
	'details',
	'history',
	'instance-history',
	'incidents',
	'input-mappings',
	'listeners',
	'operations-log',
	'output-mappings',
	'variables',
]);

function getDesignSystemOperatePath(pathname: string): string | null {
	if (LEGACY_INSTANCES_PATH.test(pathname)) {
		return null;
	}

	if (pathname === '/operate' || pathname === '/operate/') {
		return OPERATE_BASE;
	}

	const [, instanceId, tab] = PROCESS_INSTANCE_PATH.exec(pathname) ?? [];
	if (instanceId !== undefined && !PROCESS_INSTANCE_TABS.has(tab!)) {
		return `${OPERATE_BASE}/processes/${instanceId}`;
	}

	if (pathname.startsWith('/operate/')) {
		return `${OPERATE_BASE}${pathname.slice('/operate'.length).replace(LEGACY_INSTANCE_HISTORY_SUFFIX, '/history')}`;
	}

	return null;
}

export {getDesignSystemOperatePath};
