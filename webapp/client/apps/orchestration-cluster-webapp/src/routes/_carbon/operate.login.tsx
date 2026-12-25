/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute, isRedirect, redirect} from '@tanstack/react-router';
import {z} from 'zod';
import {queries} from '#/shared/http/queries';
import {LoginPage} from '#/shared/pages/shadcn.components/LoginPage';
import {ThemeProvider} from '#/shared/theme/shadcn.components/ThemeProvider';
import tailwindCss from '#/shared/theme/tailwind.css?url';

export const Route = createFileRoute('/_carbon/operate/login')({
	validateSearch: z.object({
		redirect: z
			.string()
			.refine((val) => val.startsWith('/') && !val.startsWith('//'), 'Redirect must be an in-app relative path')
			.optional(),
	}),
	beforeLoad: async ({search, location, context: {queryClient}}) => {
		try {
			await queryClient.ensureQueryData(queries.getCurrentUser());
			throw redirect({href: search.redirect ?? location.state.operateLoginReferrer ?? '/operate', replace: true});
		} catch (e) {
			if (isRedirect(e)) {
				throw e;
			}
			// Not authenticated — show login form
		}
	},
	head: () => ({
		links: [{rel: 'stylesheet', href: tailwindCss}],
	}),
	component: () => (
		<ThemeProvider>
			<LoginPage title="Operate" />
		</ThemeProvider>
	),
});
