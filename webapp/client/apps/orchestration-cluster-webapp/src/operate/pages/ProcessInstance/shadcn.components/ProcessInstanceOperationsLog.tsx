/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {EmptyState} from '@camunda/design-system';
import {FunnelX, MousePointerClick, ScrollText} from '@camunda/design-system/icons';
import {
	auditLogSortFieldEnum,
	type AuditLog,
	type QueryAuditLogsRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {createSortSearchParamSchema} from '#/shared/sortSearchParam';
import {PaginatedSortableTable} from '#/operate/shared/PaginatedSortableTable/shadcn.components/PaginatedSortableTable';
import {
	OperationsLogDetailsModal,
	type DetailsModalState,
} from '#/operate/shared/OperationsLogDetailsModal/shadcn.components/OperationsLogDetailsModal';
import {CenteredContent} from '#/operate/shared/CenteredContent/shadcn.components/CenteredContent';
import {CellActor} from '#/operate/pages/OperationsLog/shadcn.components/Cell/CellActor';
import {CellComment} from '#/operate/pages/OperationsLog/shadcn.components/Cell/CellComment';
import {CellEntityKey} from '#/operate/pages/OperationsLog/shadcn.components/Cell/CellEntityKey';
import {CellResult} from '#/operate/pages/OperationsLog/shadcn.components/Cell/CellResult';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {spaceAndCapitalize} from '#/operate/shared/utils/spaceAndCapitalize';
import {useAuditLogs} from '#/operate/pages/OperationsLog/operationsLog.queries';
import {useAuditLogsErrorNotification} from '#/operate/pages/OperationsLog/useAuditLogsErrorNotification';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {useProcessInstanceElementSelection} from '../useProcessInstanceElementSelection';
import {useProcessInstancePage} from '../useProcessInstancePage';
import type {ProcessInstanceOperationsLogSearch} from '../processInstanceOperationsLog.schema';
import {ProcessInstanceOperationsLogFilters} from './ProcessInstanceOperationsLogFilters';

const DEFAULT_SORT = {field: 'timestamp', order: 'DESC'} as const;
const sortSearchParamSchema = createSortSearchParamSchema(auditLogSortFieldEnum);

const ProcessInstanceOperationsLog: React.FC<{search: ProcessInstanceOperationsLogSearch}> = ({search}) => {
	const {t} = useTranslation();
	const {processInstanceId, search: pageSearch} = useProcessInstancePage();
	const {
		resolvedElementInstance,
		selectedElementInstanceKey,
		selectedElementInstanceCount,
		isSelectedInstancePlaceholder,
		isFetchingElementError,
		refetchElement,
		hasSelection,
	} = useProcessInstanceElementSelection();
	const [detailsModal, setDetailsModal] = useState<DetailsModalState>({isOpen: false});
	const isScopeResolved = !hasSelection || resolvedElementInstance !== null;
	const hasMultipleInstances =
		selectedElementInstanceKey === null &&
		selectedElementInstanceCount !== null &&
		selectedElementInstanceCount > 0 &&
		resolvedElementInstance === null;
	const hasNoInstances =
		isSelectedInstancePlaceholder ||
		(hasSelection && selectedElementInstanceKey === null && selectedElementInstanceCount === 0);

	const {field: sortField, order: sortOrder} = useMemo(
		() => sortSearchParamSchema.safeParse(search.sort).data ?? DEFAULT_SORT,
		[search.sort],
	);
	const filter: NonNullable<QueryAuditLogsRequestBody['filter']> = {
		category: {$neq: 'ADMIN'},
		processInstanceKey: processInstanceId,
		elementInstanceKey: resolvedElementInstance?.elementInstanceKey,
		operationType: search.operationType?.length ? {$in: search.operationType} : undefined,
		entityType: search.entityType?.length ? {$in: search.entityType} : undefined,
	};

	const {
		data,
		dataUpdatedAt,
		error,
		isPending,
		isFetching,
		isPlaceholderData,
		isFetchingPreviousPage,
		hasPreviousPage,
		fetchPreviousPage,
		isFetchingNextPage,
		hasNextPage,
		fetchNextPage,
		refetch,
	} = useAuditLogs(filter, [{field: sortField, order: sortOrder}], {
		enabled: isScopeResolved,
	});
	useAuditLogsErrorNotification(error, dataUpdatedAt);

	if (isFetchingElementError) {
		return <DataLoadErrorAlert onRetry={() => void refetchElement()} />;
	}

	if (hasMultipleInstances || hasNoInstances) {
		return (
			<CenteredContent>
				<EmptyState
					size="sm"
					headingLevel={3}
					icon={<MousePointerClick aria-hidden />}
					heading={t(
						hasMultipleInstances
							? 'operate.processInstance.ds.operationsLog.multiInstanceHeading'
							: 'operate.processInstance.ds.operationsLog.noInstancesHeading',
					)}
					description={t(
						hasMultipleInstances
							? 'operate.processInstance.operationsLog.multiInstance'
							: 'operate.processInstance.ds.operationsLog.noInstancesDescription',
					)}
				/>
			</CenteredContent>
		);
	}

	const hasFilters = Boolean(search.operationType?.length || search.entityType?.length);

	const auditLogs = data?.pages.flatMap((page) => page.items) ?? [];
	const isLoadingScope = !isScopeResolved || isPending || (isPlaceholderData && isFetching && auditLogs.length === 0);

	const columns = [
		{
			key: 'result',
			label: t('operate.processInstance.operationsLog.table.result'),
			render: (row: AuditLog) => <CellResult item={row} />,
		},
		{
			key: 'operationType',
			label: t('operate.processInstance.operationsLog.table.operationType'),
			sortKey: 'operationType',
			render: (row: AuditLog) => spaceAndCapitalize(row.operationType),
		},
		{
			key: 'entityType',
			label: t('operate.processInstance.operationsLog.table.entityType'),
			sortKey: 'entityType',
			render: (row: AuditLog) => spaceAndCapitalize(row.entityType),
		},
		{
			key: 'entityKey',
			label: t('operate.processInstance.operationsLog.table.entityKey'),
			sortKey: 'entityKey',
			render: (row: AuditLog) => <CellEntityKey item={row} tenantId={pageSearch.tenantId} />,
		},
		{
			key: 'user',
			label: t('operate.operationsLog.table.actor'),
			sortKey: 'actorId',
			render: (row: AuditLog) => <CellActor item={row} />,
		},
		{
			key: 'timestamp',
			label: t('operate.operationsLog.table.date'),
			sortKey: 'timestamp',
			isDefault: true,
			defaultOrder: 'DESC' as const,
			render: (row: AuditLog) => formatTimestamp(row.timestamp),
		},
		{
			key: 'comment',
			label: t('operate.operationsLog.table.details'),
			render: (row: AuditLog) => <CellComment item={row} setDetailsModal={setDetailsModal} />,
		},
	];

	return (
		<div className="flex h-full min-h-0 flex-col">
			<ProcessInstanceOperationsLogFilters search={search} />
			<div className="min-h-0 flex-1 p-4">
				<PaginatedSortableTable
					ariaLabel={t('operate.processInstance.operationsLog.list')}
					className="[&_td]:whitespace-nowrap [&_th]:whitespace-nowrap [&_td:last-child]:shadow-[inset_1px_0_0_var(--border)] [&_td:last-child]:sticky [&_td:last-child]:right-0 [&_td:last-child]:z-[1] [&_td:last-child]:bg-[var(--neutral-background-subtle)] [&_tr:hover_td:last-child]:bg-[var(--neutral-background-medium)] [&_th:last-child]:shadow-[inset_1px_0_0_var(--border),inset_0_-1px_0_var(--border)]! [&_th:last-child]:sticky [&_th:last-child]:right-0 [&_th:last-child]:z-10 [&_th:last-child]:bg-[var(--neutral-background-medium)]"
					columns={columns}
					rows={error === null && isScopeResolved ? auditLogs : []}
					rowKey={(row) => row.auditLogKey}
					emptyState={
						isLoadingScope ? undefined : error === null ? (
							hasFilters ? (
								<EmptyState
									size="sm"
									headingLevel={3}
									icon={<FunnelX aria-hidden />}
									heading={t('operate.processInstance.ds.operationsLog.noMatchesHeading')}
									description={t('operate.processInstance.ds.operationsLog.noMatchesDescription')}
								/>
							) : (
								<EmptyState
									size="sm"
									headingLevel={3}
									icon={<ScrollText aria-hidden />}
									heading={t('operate.processInstance.ds.operationsLog.emptyHeading')}
									description={t('operate.processInstance.ds.operationsLog.emptyDescription')}
								/>
							)
						) : (
							<DataLoadErrorAlert onRetry={() => void refetch()} />
						)
					}
					hideHeaderWhenEmpty
					isFetching={isLoadingScope || (isFetching && isPlaceholderData)}
					pagination={{
						hasPreviousPage: !isPlaceholderData && hasPreviousPage,
						hasNextPage: !isPlaceholderData && hasNextPage,
						isFetchingPreviousPage,
						isFetchingNextPage,
						fetchPreviousPage,
						fetchNextPage,
					}}
				/>
			</div>
			{detailsModal.auditLog && (
				<OperationsLogDetailsModal
					isOpen={detailsModal.isOpen}
					onClose={() => setDetailsModal({isOpen: false})}
					auditLog={detailsModal.auditLog}
				/>
			)}
		</div>
	);
};

export {ProcessInstanceOperationsLog};
