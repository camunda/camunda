/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect, useMemo, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {useQueries, useQuery, type UseQueryResult} from '@tanstack/react-query';
import {useNavigate} from '@tanstack/react-router';
import {Alert, Button, EmptyState, type DataTableColumn} from '@camunda/design-system';
import {FunnelX, ScrollText} from '@camunda/design-system/icons';
import {
	auditLogSortFieldEnum,
	type AuditLog,
	type GetProcessDefinitionResponseBody,
	type QueryAuditLogsRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {queries} from '#/shared/http/queries';
import {createSortSearchParamSchema} from '#/shared/sortSearchParam';
import {logger} from '#/operate/shared/utils/logger';
import {PanelHeader} from '#/operate/shared/PanelHeader/shadcn.components/PanelHeader';
import {PaginatedSortableTable} from '#/operate/shared/PaginatedSortableTable/shadcn.components/PaginatedSortableTable';
import {
	OperationsLogDetailsModal,
	type DetailsModalState,
} from '#/operate/shared/OperationsLogDetailsModal/shadcn.components/OperationsLogDetailsModal';
import {spaceAndCapitalize} from '#/operate/shared/utils/spaceAndCapitalize';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {CellActor} from './Cell/CellActor';
import {CellComment} from './Cell/CellComment';
import {CellDetails} from './Cell/CellDetails';
import {CellEntityKey} from './Cell/CellEntityKey';
import {CellParentEntity} from './Cell/CellParentEntity';
import {CellResult} from './Cell/CellResult';
import {useAuditLogs} from '../operationsLog.queries';
import {useAuditLogsErrorNotification} from '../useAuditLogsErrorNotification';
import {formatToISO} from '../utils';
import type {OperationsLogSearch} from '../operationsLog.schema';

const DEFAULT_SORT = {field: 'timestamp', order: 'DESC'} as const;
const sortSearchParamSchema = createSortSearchParamSchema(auditLogSortFieldEnum);

const combineDefinitionResults = (results: UseQueryResult<GetProcessDefinitionResponseBody>[]) => ({
	names: Object.fromEntries(
		results.flatMap(({data: definition}) =>
			definition ? [[definition.processDefinitionKey, definition.name ?? definition.processDefinitionId]] : [],
		),
	),
	error: results.find(({error}) => error)?.error,
});

type Props = {
	search: OperationsLogSearch;
	selectedTenantId?: string;
	selectedDefinitionKey?: string;
};

const InstancesTable: React.FC<Props> = ({search, selectedTenantId, selectedDefinitionKey}) => {
	const {t} = useTranslation();
	const navigate = useNavigate();
	const [detailsModal, setDetailsModal] = useState<DetailsModalState>({isOpen: false});

	const {
		data: decisionDefinitions,
		isError: isDecisionDefinitionError,
		isFetching: isFetchingDecisionDefinitions,
		refetch: refetchDecisionDefinitions,
	} = useQuery({...queries.queryDecisionDefinitions({page: {limit: 1000}}), retry: false});
	const decisionDefinitionNameMap = useMemo(
		() => Object.fromEntries(decisionDefinitions?.items.map((def) => [def.decisionDefinitionKey, def.name]) ?? []),
		[decisionDefinitions],
	);

	const {field: sortField, order: sortOrder} = useMemo(
		() => sortSearchParamSchema.safeParse(search.sort).data ?? DEFAULT_SORT,
		[search.sort],
	);

	const requestFilter: NonNullable<QueryAuditLogsRequestBody['filter']> = {
		category: {$neq: 'ADMIN'},
		processDefinitionKey: selectedDefinitionKey,
		processDefinitionId: search.process && search.version === undefined ? search.process : undefined,
		processInstanceKey: search.processInstanceKey,
		tenantId: selectedTenantId,
		operationType: search.operationType?.length ? {$in: search.operationType} : undefined,
		entityType: search.entityType?.length ? {$in: search.entityType} : undefined,
		result: search.result,
		timestamp:
			search.timestampAfter || search.timestampBefore
				? {$gt: formatToISO(search.timestampAfter), $lt: formatToISO(search.timestampBefore)}
				: undefined,
		actorId: search.actorId,
	};

	const {
		data,
		dataUpdatedAt,
		error,
		status,
		isFetching,
		isPlaceholderData,
		refetch,
		isFetchingPreviousPage,
		hasPreviousPage,
		fetchPreviousPage,
		isFetchingNextPage,
		hasNextPage,
		fetchNextPage,
	} = useAuditLogs(requestFilter, [{field: sortField, order: sortOrder}]);

	useAuditLogsErrorNotification(error, dataUpdatedAt);

	const auditLogs = useMemo(() => data?.pages.flatMap((page) => page.items) ?? [], [data]);
	const processDefinitionKeys = useMemo(
		() => [...new Set(auditLogs.map((log) => log.processDefinitionKey).filter((key): key is string => Boolean(key)))],
		[auditLogs],
	);
	const {names: processDefinitionNameMap, error: definitionError} = useQueries({
		queries: processDefinitionKeys.map((key) => ({...queries.getProcessDefinition(key), retry: false})),
		combine: combineDefinitionResults,
	});
	useEffect(() => {
		if (definitionError) {
			logger.error(definitionError);
		}
	}, [definitionError]);
	const processName = useCallback(
		(row: AuditLog) =>
			row.processDefinitionKey
				? (processDefinitionNameMap[row.processDefinitionKey] ?? row.processDefinitionId ?? row.processDefinitionKey)
				: undefined,
		[processDefinitionNameMap],
	);
	const totalCount = data?.pages.at(0)?.page.totalItems ?? 0;
	const hasMoreTotalItems = data?.pages.at(0)?.page.hasMoreTotalItems ?? false;

	const hasAnyFilter =
		search.tenantId !== undefined ||
		search.process !== undefined ||
		search.version !== undefined ||
		search.processInstanceKey !== undefined ||
		search.operationType !== undefined ||
		search.entityType !== undefined ||
		search.result !== undefined ||
		search.actorId !== undefined ||
		search.timestampAfter !== undefined ||
		search.timestampBefore !== undefined;

	const isLoading = status === 'pending' || (status === 'success' && isFetching && isPlaceholderData);

	const emptyState =
		status === 'error' ? (
			<div className="w-full p-2">
				<Alert variant="destructive" title={t('operate.operationsLog.notifications.fetchFailed')}>
					<Button variant="ghost" size="sm" disabled={isFetching} onClick={() => void refetch()}>
						{t('errorGenericErrorPageButtonLabel')}
					</Button>
				</Alert>
			</div>
		) : hasAnyFilter ? (
			<EmptyState
				size="sm"
				headingLevel={3}
				icon={<FunnelX aria-hidden />}
				heading={t('operate.operationsLog.ds.emptyState.noResultsTitle')}
				description={t('operate.operationsLog.ds.emptyState.noResultsDescription')}
				action={
					<Button size="sm" onClick={() => void navigate({to: '.', search: {}})}>
						{t('operate.shared.ds.clearFilters')}
					</Button>
				}
			/>
		) : (
			<EmptyState
				size="sm"
				headingLevel={3}
				icon={<ScrollText aria-hidden />}
				heading={t('operate.operationsLog.emptyState.noItemsTitle')}
				description={t('operate.operationsLog.emptyState.noItemsDescription')}
			/>
		);

	const columns = useMemo<Array<DataTableColumn<AuditLog> & {id: string}>>(
		() => [
			{
				id: 'result',
				header: t('operate.operationsLog.table.result'),
				cell: ({row}) => <CellResult item={row.original} />,
			},
			{
				id: 'operationType',
				header: t('operate.operationsLog.table.operationType'),
				enableSorting: true,
				cell: ({row}) => spaceAndCapitalize(row.original.operationType),
			},
			{
				id: 'entityType',
				header: t('operate.operationsLog.table.entityType'),
				enableSorting: true,
				cell: ({row}) => spaceAndCapitalize(row.original.entityType),
			},
			{
				id: 'entityKey',
				header: t('operate.operationsLog.table.entityKey'),
				enableSorting: true,
				cell: ({row}) => (
					<CellEntityKey
						item={row.original}
						processDefinitionName={processName(row.original)}
						decisionDefinitionName={
							row.original.decisionDefinitionKey
								? decisionDefinitionNameMap[row.original.decisionDefinitionKey]
								: undefined
						}
					/>
				),
			},
			{
				id: 'parentEntity',
				header: t('operate.operationsLog.table.parentEntity'),
				cell: ({row}) => <CellParentEntity item={row.original} processDefinitionName={processName(row.original)} />,
			},
			{
				id: 'details',
				header: t('operate.operationsLog.table.details'),
				cell: ({row}) => <CellDetails item={row.original} />,
			},
			{
				id: 'actorId',
				header: t('operate.operationsLog.table.actor'),
				enableSorting: true,
				cell: ({row}) => <CellActor item={row.original} />,
			},
			{
				id: 'timestamp',
				header: t('operate.operationsLog.table.date'),
				enableSorting: true,
				cell: ({row}) => formatTimestamp(row.original.timestamp),
			},
			{
				id: 'comment',
				header: t('operate.operationsLog.table.actions'),
				cell: ({row}) => <CellComment item={row.original} setDetailsModal={setDetailsModal} />,
			},
		],
		[t, processName, decisionDefinitionNameMap],
	);

	return (
		<section className="flex h-full flex-col">
			<PanelHeader
				title={t('operate.operationsLog.title')}
				className="bg-transparent"
				count={status === 'success' && !isPlaceholderData ? totalCount : undefined}
				hasMoreTotalItems={status === 'success' && !isPlaceholderData && hasMoreTotalItems}
			/>
			{isDecisionDefinitionError && status === 'success' && !isPlaceholderData && (
				<div className="flex flex-col items-start gap-2 p-2">
					<Alert
						variant="destructive"
						role="alert"
						title={t('operate.operationsLog.decisionDefinitionsLookupFailed')}
						className="w-full"
					/>
					<Button
						variant="ghost"
						size="sm"
						disabled={isFetchingDecisionDefinitions}
						onClick={() => void refetchDecisionDefinitions()}
					>
						{t('operate.operationsLog.decisionDefinitionsRetry')}
					</Button>
				</div>
			)}
			<div className="min-h-0 flex-1 p-4">
				<PaginatedSortableTable<AuditLog>
					columns={columns}
					rows={status === 'error' ? [] : auditLogs}
					rowKey={(row) => row.auditLogKey}
					ariaLabel={t('operate.operationsLog.table.tableLabel')}
					defaultSort={DEFAULT_SORT}
					isFetching={isLoading}
					loadingRowCount={5}
					emptyState={isLoading ? undefined : emptyState}
					hideHeaderWhenEmpty
					pagination={{
						hasPreviousPage: status === 'success' && !isPlaceholderData && hasPreviousPage,
						hasNextPage: status === 'success' && !isPlaceholderData && hasNextPage,
						isFetchingPreviousPage,
						isFetchingNextPage,
						fetchPreviousPage,
						fetchNextPage,
					}}
					data-testid="operations-log-table"
				/>
			</div>
			{detailsModal.auditLog && (
				<OperationsLogDetailsModal
					isOpen={detailsModal.isOpen}
					onClose={() => setDetailsModal({isOpen: false})}
					auditLog={detailsModal.auditLog}
				/>
			)}
		</section>
	);
};

export {InstancesTable};
