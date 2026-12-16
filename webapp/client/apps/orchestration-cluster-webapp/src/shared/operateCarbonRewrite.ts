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
const CARBON_BASE_PREFIX = /^\/operate-carbon(?=$|[/?#])/;
const OPERATE_LOGIN = '/operate/login';

function isCarbonOperatePath(pathname: string) {
	return (
		pathname === OPERATE_BASE ||
		(pathname.startsWith(`${OPERATE_BASE}/`) && pathname !== OPERATE_LOGIN && pathname !== `${OPERATE_LOGIN}/`)
	);
}

function toPublicOperatePath(path: string) {
	return path.replace(CARBON_BASE_PREFIX, OPERATE_BASE);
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
			const publicUrl = new URL(url);
			publicUrl.pathname = toPublicOperatePath(url.pathname);
			return publicUrl;
		},
	};
}

export {operateCarbonRewrite, toPublicOperatePath};
