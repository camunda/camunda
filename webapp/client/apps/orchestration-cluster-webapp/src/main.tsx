/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import ReactDOM from 'react-dom/client';
import {
	RouterProvider,
	composeRewrites,
	createRouter,
	parseSearchWith,
	stringifySearchWith,
} from '@tanstack/react-router';
import {routeTree} from './routeTree.gen';
import {QueryClientProvider} from '@tanstack/react-query';
import {reactQueryClient} from '#/shared/http/reactQueryClient';
import {initI18next} from '#/shared/i18n/i18next';
import {getBootConfig} from '#/shared/config/getBootConfig';
import {parseSearchValueSafe} from '#/shared/parseSearchValueSafe';
import {loadOsano} from '#/shared/osano';
import {preserveProcessSearchStrings} from '#/operate/shared/utils/migrateLegacyProcessSearch';
import {isRuntimeFeatureEnabled, toggleRuntimeFeature} from '#/shared/feature-flags';
import {runtimeFeatureSchema} from '#/shared/runtime-feature';
import {operateCarbonRewrite} from '#/shared/operateCarbonRewrite';

initI18next();

window.toggleFeature = (flagName) => {
	const result = runtimeFeatureSchema.safeParse(flagName);

	if (!result.success) {
		console.warn(`Unknown feature "${flagName}". Available: ${runtimeFeatureSchema.options.join(', ')}`);
		return;
	}

	toggleRuntimeFeature(result.data);
	window.location.reload();
};

const router = createRouter({
	routeTree,
	basepath: getBootConfig().baseName,
	defaultPreload: 'intent',
	defaultPreloadStaleTime: 0,
	scrollRestoration: true,
	parseSearch: parseSearchWith(parseSearchValueSafe),
	stringifySearch: stringifySearchWith(JSON.stringify, parseSearchValueSafe),
	rewrite: composeRewrites([
		{input: preserveProcessSearchStrings},
		operateCarbonRewrite(isRuntimeFeatureEnabled('operateDesignSystem')),
	]),
	context: {
		queryClient: reactQueryClient,
	},
});

declare module '@tanstack/react-router' {
	interface Register {
		router: typeof router;
	}
}

const rootElement = document.getElementById('app')!;

if (!rootElement.innerHTML) {
	const root = ReactDOM.createRoot(rootElement);

	loadOsano().finally(() => {
		root.render(
			<QueryClientProvider client={reactQueryClient}>
				<RouterProvider router={router} />
			</QueryClientProvider>,
		);
	});
}
