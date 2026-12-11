/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {LocationRewrite} from '@tanstack/react-router';

const OPERATE_BASE = '/operate';
const OPERATE_CARBON_BASE = '/operate-carbon';
const OPERATE_LOGIN = '/operate/login';

function isCarbonOperatePath(pathname: string) {
	return pathname === OPERATE_BASE || (pathname.startsWith(`${OPERATE_BASE}/`) && pathname !== OPERATE_LOGIN);
}

function toPublicOperatePath(path: string) {
	if (path === OPERATE_CARBON_BASE || path.startsWith(`${OPERATE_CARBON_BASE}/`)) {
		return `${OPERATE_BASE}${path.slice(OPERATE_CARBON_BASE.length)}`;
	}

	return path;
}

function operateCarbonRewrite(isDesignSystemEnabled: boolean): LocationRewrite {
	if (isDesignSystemEnabled) {
		return {
			input: ({url}) => {
				url.pathname = toPublicOperatePath(url.pathname);
				return url;
			},
		};
	}

	return {
		input: ({url}) => {
			if (isCarbonOperatePath(url.pathname)) {
				url.pathname = `${OPERATE_CARBON_BASE}${url.pathname.slice(OPERATE_BASE.length)}`;
			}
			return url;
		},
		output: ({url}) => {
			url.pathname = toPublicOperatePath(url.pathname);
			return url;
		},
	};
}

export {operateCarbonRewrite, toPublicOperatePath};
