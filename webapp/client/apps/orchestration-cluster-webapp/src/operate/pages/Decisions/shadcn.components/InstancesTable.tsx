/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {useMemo, useState} from 'react';
import {createLink} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {Link, type DataTableColumn} from '@camunda/design-system';
import type {DecisionInstance} from '@camunda/camunda-api-zod-schemas/8.11';
import {PanelHeader} from '#/operate/shared/PanelHeader/shadcn.components/PanelHeader';
import {PaginatedSortableTable} from '#/operate/shared/PaginatedSortableTable/shadcn.components/PaginatedSortableTable';
import {StateIcon} from '#/operate/shared/StateIcon/shadcn.components/StateIcon';
import {DataLoadErrorAlert} from '#/operate/shared/DataLoadErrorAlert/shadcn.components/DataLoadErrorAlert';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {useInstancesSelection} from '#/operate/shared/hooks/useInstancesSelection';
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {formatEvaluationDate} from '#/operate/shared/utils/formatEvaluationDate';
import {useDecisionInstancesSearch} from '../useDecisionInstancesSearch';
import type {DecisionsSearch} from '../decisionsFilter';
import {BulkDeleteDialog} from './BulkDeleteDialog';
import {useBulkDelete} from './useBulkDelete';

type Props = {
	search: DecisionsSearch;
};

const EMPTY_VALUE = '--';

const TableLink: React.FC<React.ComponentProps<'a'>> = (props) => <Link {...props} />;
const ProcessInstanceLink = createLink(TableLink);
const DecisionInstanceLink = createLink(TableLink);

const InstancesTable: React.FC<Props> = ({search}) => {
	const {t} = useTranslation();
	const {
		decisionInstances,
		totalCount,
		hasMoreTotalItems,
		status,
		isFetching,
		isFetchingPreviousPage,
		hasPreviousPage,
		fetchPreviousPage,
		isFetchingNextPage,
		hasNextPage,
		fetchNextPage,
		filter,
		refetch,
	} = useDecisionInstancesSearch(search);

	const isRefreshing = isFetching && !isFetchingPreviousPage && !isFetchingNextPage;
	const selection = useInstancesSelection(totalCount);

	const bulkDelete = useBulkDelete({
		selectedCount: selection.selectedCount,
		isCountTruncated: hasMoreTotalItems && (selection.isAllSelected || selection.excludedIds.length > 0),
		includedIds: selection.includedIds,
		excludedIds: selection.excludedIds,
		filter,
		onDeleted: selection.reset,
		onDiscard: selection.reset,
	});

	const searchKey = JSON.stringify(search);
	const [appliedSearchKey, setAppliedSearchKey] = useState(searchKey);
	if (appliedSearchKey !== searchKey) {
		setAppliedSearchKey(searchKey);
		selection.reset();
	}

	const isTenantColumnVisible =
		getClientConfig().deployment.isMultiTenancyEnabled && !isSpecificTenant(search.tenantId);
	const hasBusinessIds = decisionInstances.some(({businessId}) => Boolean(businessId));

	const columns = useMemo<Array<DataTableColumn<DecisionInstance> & {id: string}>>(
		() => [
			{
				id: 'decisionDefinitionName',
				enableSorting: true,
				header: t('operate.decisions.instancesTable.name'),
				cell: ({row}) => (
					<div className="flex items-center gap-2">
						<StateIcon state={row.original.state} size={20} />
						<span className="sr-only">
							{row.original.state === 'FAILED'
								? t('operate.decisions.instancesTable.stateFailed')
								: t('operate.decisions.instancesTable.stateEvaluated')}
						</span>
						<span>{row.original.decisionDefinitionName}</span>
					</div>
				),
			},
			{
				id: 'decisionEvaluationInstanceKey',
				enableSorting: true,
				header: t('operate.decisions.ds.instancesTable.decisionInstanceKey'),
				cell: ({row}) => (
					<DecisionInstanceLink
						to="/operate/decisions/$decisionInstanceId"
						params={{decisionInstanceId: row.original.decisionEvaluationInstanceKey}}
						title={t('operate.decisions.instancesTable.viewDecisionInstance', {
							key: row.original.decisionEvaluationInstanceKey,
						})}
						aria-label={t('operate.decisions.instancesTable.viewDecisionInstance', {
							key: row.original.decisionEvaluationInstanceKey,
						})}
					>
						{row.original.decisionEvaluationInstanceKey}
					</DecisionInstanceLink>
				),
			},
			{
				id: 'decisionDefinitionVersion',
				enableSorting: true,
				header: t('operate.decisions.instancesTable.version'),
				cell: ({row}) => row.original.decisionDefinitionVersion,
			},
			...(hasBusinessIds
				? [
						{
							id: 'businessId',
							enableSorting: true,
							header: t('operate.decisions.instancesTable.businessId'),
							cell: ({row}) => row.original.businessId ?? EMPTY_VALUE,
						} satisfies DataTableColumn<DecisionInstance>,
					]
				: []),
			...(isTenantColumnVisible
				? [
						{
							id: 'tenantId',
							enableSorting: true,
							header: t('operate.decisions.instancesTable.tenant'),
							cell: ({row}) => row.original.tenantId,
						} satisfies DataTableColumn<DecisionInstance>,
					]
				: []),
			{
				id: 'evaluationDate',
				enableSorting: true,
				header: t('operate.decisions.ds.instancesTable.evaluationDate'),
				cell: ({row}) => formatEvaluationDate(row.original.evaluationDate),
			},
			{
				id: 'processInstanceKey',
				enableSorting: true,
				header: t('operate.decisions.ds.instancesTable.processInstanceKey'),
				cell: ({row}) =>
					row.original.processInstanceKey && row.original.processInstanceKey !== '-1' ? (
						<ProcessInstanceLink
							to={`${OPERATE_PROCESSES_BASE}/$processInstanceId` as const}
							params={{processInstanceId: row.original.processInstanceKey}}
							title={t('operate.decisions.instancesTable.viewProcessInstance', {
								key: row.original.processInstanceKey,
							})}
							aria-label={t('operate.decisions.instancesTable.viewProcessInstance', {
								key: row.original.processInstanceKey,
							})}
						>
							{row.original.processInstanceKey}
						</ProcessInstanceLink>
					) : (
						EMPTY_VALUE
					),
			},
		],
		[hasBusinessIds, isTenantColumnVisible, t],
	);

	const emptyState =
		status === 'error' ? (
			<DataLoadErrorAlert onRetry={() => void refetch()} />
		) : (
			<>
				<p>{t('operate.decisions.ds.instancesTable.emptyMessage')}</p>
				{filter === undefined && <p>{t('operate.decisions.ds.instancesTable.emptyAdditionalInfo')}</p>}
			</>
		);

	return (
		<section className="flex h-full flex-col">
			<PanelHeader
				title={t('operate.decisions.ds.instancesTable.title')}
				count={totalCount}
				hasMoreTotalItems={hasMoreTotalItems}
			/>
			<PaginatedSortableTable<DecisionInstance>
				columns={columns}
				rows={decisionInstances}
				rowKey={(row) => row.decisionEvaluationInstanceKey}
				ariaLabel={t('operate.decisions.instancesTable.tableLabel')}
				defaultSort={{field: 'evaluationDate', order: 'DESC'}}
				className="[&_[data-slot=table-container]]:overflow-x-auto [&_[data-slot=table]]:min-w-[48rem]"
				isFetching={isRefreshing}
				emptyState={emptyState}
				selectionType={filter === undefined ? undefined : 'checkbox'}
				selectAllLabel={t('operate.decisions.instancesTable.selectAll')}
				selectRowLabel={(id) => t('operate.decisions.instancesTable.selectRow', {key: id})}
				checkIsAllSelected={() => selection.isAllSelected}
				checkIsIndeterminate={() => selection.isIndeterminate}
				checkIsRowSelected={selection.isRowSelected}
				selectedCount={selection.selectedCount}
				onSelectAll={() => {
					if (!isRefreshing) {
						selection.selectAll();
					}
				}}
				onSelect={(id) => {
					if (!isRefreshing) {
						selection.select(id);
					}
				}}
				onReset={selection.reset}
				batchActions={bulkDelete.batchActions}
				selectionCountLabel={bulkDelete.selectionCountLabel}
				batchActionsLabel={t('operate.decisions.toolbar.bulkActionsLabel')}
				batchActionsCancelLabel={t('operate.decisions.toolbar.discard')}
				pagination={{
					hasPreviousPage: hasPreviousPage && !isRefreshing,
					hasNextPage: hasNextPage && !isRefreshing,
					isFetchingPreviousPage,
					isFetchingNextPage,
					fetchPreviousPage,
					fetchNextPage,
				}}
				borderless
			/>
			<BulkDeleteDialog {...bulkDelete.dialogProps} />
		</section>
	);
};

export {InstancesTable};
