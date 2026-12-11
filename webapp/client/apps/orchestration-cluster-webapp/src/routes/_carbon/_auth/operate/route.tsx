/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createFileRoute, redirect, type RegisteredRouter} from '@tanstack/react-router';
import {getDesignSystemOperatePath} from '#/operate/shared/utils/getDesignSystemOperatePath';
import {migrateLegacyProcessSearch} from '#/operate/shared/utils/migrateLegacyProcessSearch';
import {withCanonicalProcessesSearch} from '#/operate/pages/Processes/processesFilter';
import {OPERATE_BASE} from '#/shared/operateBase';
import {ENABLE_DS_MIGRATION} from '#/shared/feature-flags';
import {ComponentAccessDeniedError, ComponentNotAvailableError, ForbiddenError} from '#/shared/errors';
import {assertComponentAccessible} from '#/shared/componentAccess';
import {queries} from '#/shared/http/queries';
import {ComponentAccessDeniedPage} from '#/shared/pages/ComponentAccessDeniedPage';
import {ForbiddenPage} from '#/shared/pages/ForbiddenPage';
import {NotFoundPage} from '#/shared/pages/NotFoundPage';

type FileRouteTypes = RegisteredRouter['routeTree']['types']['fileRouteTypes'];

export const Route = createFileRoute('/_carbon/_auth/operate')({
	beforeLoad: async ({context: {queryClient}, location}) => {
		const designSystemPath = ENABLE_DS_MIGRATION ? getDesignSystemOperatePath(location.pathname) : null;

		if (designSystemPath !== null) {
			const search = migrateLegacyProcessSearch(location) ?? location.search;
			throw redirect({
				to: designSystemPath as FileRouteTypes['to'],
				search: designSystemPath === `${OPERATE_BASE}/processes` ? withCanonicalProcessesSearch(search) : search,
				hash: location.hash,
				replace: true,
			});
		}

		const {authorizedComponents} = await queryClient.ensureQueryData(queries.getCurrentUser());
		assertComponentAccessible('operate', authorizedComponents);
	},
	errorComponent: ({error}) => {
		if (error instanceof ComponentAccessDeniedError) {
			return (
				<div className="cds--content">
					<ComponentAccessDeniedPage />
				</div>
			);
		}

		if (error instanceof ComponentNotAvailableError || error instanceof ForbiddenError) {
			return (
				<div className="cds--content">
					<ForbiddenPage />
				</div>
			);
		}
		throw error;
	},
	notFoundComponent: () => (
		<div className="cds--content">
			<NotFoundPage />
		</div>
	),
	head: () => ({
		meta: [
			{
				title: 'Operate - Camunda',
			},
		],
	}),
});
