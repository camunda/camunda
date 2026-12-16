/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback} from 'react';
import c4FormJsCss from '@bpmn-io/c4-theme/assets/form-js.css?url';
import c4TokensCss from '@bpmn-io/c4-theme/assets/tokens.css?url';
import formJsCss from '@bpmn-io/form-js-viewer/dist/assets/form-js.css?url';
import {createFileRoute, useNavigate, useRouter, type ErrorComponentProps} from '@tanstack/react-router';
import {useQueryClient, useSuspenseQuery} from '@tanstack/react-query';
import {queries} from '#/shared/http/queries';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {
	StartProcessFormModal,
	StartProcessFormModalError,
	StartProcessFormModalSkeleton,
	type StartProcessFormModalErrorVariant,
} from '#/tasklist/modules/processes/components/StartProcessFormModal';
import {useUploadDocuments} from '#/tasklist/modules/form-js/useUploadDocuments';
import {tryParseJSON} from '#/tasklist/modules/json/tryParseJSON';
import {
	ForbiddenError,
	NotFoundError,
	ProcessStartFormImportError,
	ProcessStartFormNotDeployedError,
	ProcessStartFormNotFoundError,
} from '#/shared/errors';
import {useStartProcess} from '#/tasklist/modules/processes/useStartProcess';

function useCloseStartProcessForm() {
	const search = Route.useSearch();
	const navigate = useNavigate();

	return useCallback(() => navigate({to: '/tasklist/processes', search}), [navigate, search]);
}

function isProcessStartFormNotDeployedError(error: unknown) {
	return (
		error instanceof ProcessStartFormNotDeployedError ||
		(error instanceof Error && error.name === 'ProcessStartFormNotDeployedError')
	);
}

function getErrorVariant(error: unknown): StartProcessFormModalErrorVariant {
	if (error instanceof ProcessStartFormImportError) {
		return 'schema-import-failed';
	}

	if (isProcessStartFormNotDeployedError(error)) {
		return 'form-not-deployed';
	}

	if (error instanceof ProcessStartFormNotFoundError || error instanceof NotFoundError) {
		return 'not-found';
	}

	if (error instanceof ForbiddenError) {
		return 'forbidden';
	}

	return 'load-failed';
}

export const Route = createFileRoute('/_shadcn/_auth/tasklist/processes/$processDefinitionKey/start')({
	head: () => ({
		links: [
			{rel: 'stylesheet', href: formJsCss},
			{rel: 'stylesheet', href: c4TokensCss},
			{rel: 'stylesheet', href: c4FormJsCss},
		],
	}),
	loader: async ({context: {queryClient}, params: {processDefinitionKey}}) => {
		const process = await queryClient.ensureQueryData(queries.getProcessDefinition(processDefinitionKey));

		if (!process.hasStartForm) {
			throw new ProcessStartFormNotFoundError();
		}

		try {
			await queryClient.ensureQueryData(queries.getProcessStartForm(processDefinitionKey));
		} catch (error) {
			if (error instanceof NotFoundError) {
				throw new ProcessStartFormNotDeployedError();
			}

			throw error;
		}
	},
	pendingComponent: function StartProcessFormPending() {
		const {processDefinitionKey} = Route.useParams();
		const close = useCloseStartProcessForm();

		return <StartProcessFormModalSkeleton processDisplayName={processDefinitionKey} onClose={close} />;
	},
	errorComponent: function StartProcessFormRouteError({error, reset}: ErrorComponentProps) {
		const {processDefinitionKey} = Route.useParams();
		const close = useCloseStartProcessForm();
		const router = useRouter();
		const queryClient = useQueryClient();
		const variant = getErrorVariant(error);
		const retry = useCallback(async () => {
			reset();
			await queryClient.resetQueries({
				queryKey: queries.getProcessStartForm(processDefinitionKey).queryKey,
				exact: true,
			});
			await router.invalidate();
		}, [processDefinitionKey, queryClient, reset, router]);

		return (
			<StartProcessFormModalError
				processDisplayName={processDefinitionKey}
				variant={variant}
				onClose={close}
				onRetry={variant === 'load-failed' ? retry : undefined}
			/>
		);
	},
	component: function StartProcessFormRoute() {
		const {processDefinitionKey} = Route.useParams();
		const {data: process} = useSuspenseQuery(queries.getProcessDefinition(processDefinitionKey));
		const {data: form} = useSuspenseQuery({
			...queries.getProcessStartForm(processDefinitionKey),
			refetchOnReconnect: false,
			refetchOnWindowFocus: false,
		});
		const {startProcess} = useStartProcess();
		const {mutateAsync: uploadDocuments} = useUploadDocuments();
		const close = useCloseStartProcessForm();
		const handleOnSubmit = useCallback(
			async (partialVariables: {name: string; value: string}[]) => {
				const variables = partialVariables.reduce<Record<string, unknown>>((result, {name, value}) => {
					result[name] = tryParseJSON(value);
					return result;
				}, {});

				startProcess(process, variables);
			},
			[process, startProcess],
		);

		return (
			<StartProcessFormModal
				processDisplayName={process.name ?? process.processDefinitionId}
				schema={form.schema}
				isMultiTenancyEnabled={getClientConfig().deployment.isMultiTenancyEnabled}
				tenantId={process.tenantId}
				onClose={close}
				onFileUpload={uploadDocuments}
				onSubmit={handleOnSubmit}
			/>
		);
	},
});
