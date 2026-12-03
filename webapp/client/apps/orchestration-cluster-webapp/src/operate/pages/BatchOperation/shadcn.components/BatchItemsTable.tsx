/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {cn} from '#/shared/cn';
import {useMemo} from 'react';
import {useTranslation} from 'react-i18next';
import {createLink} from '@tanstack/react-router';
import {Alert, Button, EmptyState, Link, type DataTableColumn} from '@camunda/design-system';
import {ListChecks} from '@camunda/design-system/icons';
import type {BatchOperationItem, BatchOperationType} from '@camunda/camunda-api-zod-schemas/8.11';
import {PaginatedSortableTable} from '#/operate/shared/PaginatedSortableTable/shadcn.components/PaginatedSortableTable';
import {PanelHeader} from '#/operate/shared/PanelHeader/shadcn.components/PanelHeader';
import {formatDate} from '../utils';
import {useBatchOperationItems} from '../useBatchOperationItems';
import {ItemKeyCell} from './ItemKeyCell';
import {StateCell} from './StateCell';

type Props = {
	batchOperationKey: string;
	batchOperationType: BatchOperationType | null | undefined;
};

const TABLE_CONTAINER_CLASSES = [
	'[&_tr:has([data-item-outcome=failed])>td:first-child]:[box-shadow:inset_3px_0_0_var(--danger-border-strong)]',
	'[&_tr:has([data-item-outcome=failed])+tr[data-slot=data-table-expansion-row]>td:first-child]:[box-shadow:inset_3px_0_0_var(--danger-border-strong)]',
	'[&_tr:has([data-item-outcome=completed])>td:first-child]:[box-shadow:inset_3px_0_0_var(--success-border-strong)]',
].join(' ');

const TableLink: React.FC<React.ComponentProps<'a'>> = (props) => <Link className="underline" {...props} />;
const ProcessInstanceLink = createLink(TableLink);

type ProcessInstanceKeyCellProps = {
	/** `null` for items that do not target a process instance (e.g. decision or definition items). */
	processInstanceKey: string | null;
	fallbackText: string;
	label: string;
	disableLink?: boolean;
};

const ProcessInstanceKeyCell: React.FC<ProcessInstanceKeyCellProps> = ({
	processInstanceKey,
	fallbackText,
	label,
	disableLink = false,
}) =>
	processInstanceKey === null ? (
		<>{fallbackText}</>
	) : (
		<ItemKeyCell itemKey={processInstanceKey} fallbackText={fallbackText}>
			{disableLink ? undefined : (
				<ProcessInstanceLink
					to={`${OPERATE_PROCESSES_BASE}/$processInstanceId` as const}
					params={{processInstanceId: processInstanceKey}}
					title={label}
					aria-label={label}
				>
					{processInstanceKey}
				</ProcessInstanceLink>
			)}
		</ItemKeyCell>
	);

const BatchItemsTable: React.FC<Props> = ({batchOperationKey, batchOperationType}) => {
	const {t} = useTranslation();
	const {
		items,
		totalItems,
		hasMoreTotalItems,
		status,
		isFetching,
		hasPreviousPage,
		fetchPreviousPage,
		isFetchingPreviousPage,
		hasNextPage,
		fetchNextPage,
		isFetchingNextPage,
		isFetchNextPageError,
		isFetchPreviousPageError,
		refetch,
	} = useBatchOperationItems(batchOperationKey);

	const columns = useMemo<DataTableColumn<BatchOperationItem>[]>(() => {
		const state: DataTableColumn<BatchOperationItem> = {
			id: 'state',
			header: t('operate.batchOperation.itemsTable.state'),
			cell: ({row}) => <StateCell item={row.original} />,
		};
		const processedDate: DataTableColumn<BatchOperationItem> = {
			id: 'processedDate',
			header: t('operate.batchOperation.itemsTable.date'),
			cell: ({row}) => formatDate(row.original.processedDate),
		};
		const processInstanceKey: DataTableColumn<BatchOperationItem> = {
			id: 'processInstanceKey',
			header: t('operate.batchOperation.itemsTable.processInstanceKey'),
			cell: ({row}) => (
				<ProcessInstanceKeyCell
					processInstanceKey={row.original.processInstanceKey}
					fallbackText={t('operate.batchOperation.itemsTable.noProcessInstance')}
					label={t('operate.batchOperation.itemsTable.viewProcessInstance', {key: row.original.processInstanceKey})}
				/>
			),
		};

		if (batchOperationType === 'DELETE_DECISION_INSTANCE') {
			return [
				{
					id: 'decisionInstanceKey',
					header: t('operate.batchOperation.itemsTable.decisionInstanceKey'),
					cell: ({row}) => (
						<ItemKeyCell
							itemKey={row.original.itemKey}
							fallbackText={t('operate.batchOperation.itemsTable.noDecisionInstance')}
						/>
					),
				},
				state,
				processedDate,
			];
		}

		if (batchOperationType === 'DELETE_PROCESS_INSTANCE') {
			return [
				{
					id: 'processInstanceKey',
					header: t('operate.batchOperation.itemsTable.processInstanceKey'),
					cell: ({row}) => (
						<ProcessInstanceKeyCell
							processInstanceKey={row.original.processInstanceKey}
							fallbackText={t('operate.batchOperation.itemsTable.noProcessInstance')}
							label={t('operate.batchOperation.itemsTable.viewProcessInstance', {
								key: row.original.processInstanceKey,
							})}
							disableLink={row.original.state === 'COMPLETED'}
						/>
					),
				},
				state,
				processedDate,
			];
		}

		if (batchOperationType === 'RESOLVE_INCIDENT') {
			return [
				processInstanceKey,
				{
					id: 'incidentKey',
					header: t('operate.batchOperation.itemsTable.incidentKey'),
					cell: ({row}) => (
						<ItemKeyCell
							itemKey={row.original.itemKey}
							fallbackText={t('operate.batchOperation.itemsTable.noIncident')}
						/>
					),
				},
				state,
				processedDate,
			];
		}

		return [processInstanceKey, state, processedDate];
	}, [batchOperationType, t]);

	const isError = status === 'error';
	const showItemsTable = status !== 'error' || items.length > 0;
	const retry = isFetchNextPageError ? fetchNextPage : isFetchPreviousPageError ? fetchPreviousPage : refetch;
	const retryButton = (
		<Button variant="secondary" size="sm" loading={isFetching} onClick={() => void retry()}>
			{t('operate.batchOperation.itemsTable.retry')}
		</Button>
	);

	return (
		<section aria-label={t('operate.batchOperation.itemsTable.title')} className="flex min-h-0 flex-1 flex-col">
			<PanelHeader
				title={t('operate.batchOperation.itemsTable.title')}
				count={totalItems}
				hasMoreTotalItems={hasMoreTotalItems}
			/>
			{isError && (
				<div>
					{items.length > 0 ? (
						<Alert
							variant="destructive"
							title={t('operate.shared.errorMessage.message')}
							description={t('operate.batchOperation.itemsTable.retryHint')}
							className="rounded-none border-x-0"
						>
							{retryButton}
						</Alert>
					) : (
						<Alert
							variant="destructive"
							title={t('operate.shared.errorMessage.message')}
							description={t('operate.batchOperation.itemsTable.retryHint')}
							className="rounded-none border-x-0"
						>
							<Button variant="secondary" size="sm" loading={isFetching} onClick={() => void refetch()}>
								{t('errorGenericErrorPageButtonLabel')}
							</Button>
						</Alert>
					)}
					<div role="status" className={cn('text-sm', isFetching && 'px-4 pb-4')}>
						{isFetching ? t('operate.batchOperation.itemsTable.retrying') : null}
					</div>
				</div>
			)}
			{showItemsTable && (
				<div className="flex min-h-0 flex-1 flex-col">
					<PaginatedSortableTable<BatchOperationItem>
						size="md"
						columns={columns}
						rows={items}
						rowKey={(row) => row.itemKey}
						ariaLabel={t('operate.batchOperation.ds.itemsTable.tableLabel')}
						expandRowLabel={t('operate.batchOperation.ds.itemsTable.expandFailure')}
						collapseRowLabel={t('operate.batchOperation.ds.itemsTable.collapseFailure')}
						expansion={(row) =>
							row.errorMessage ? (
								<p className="m-0 text-sm break-words whitespace-pre-wrap [overflow-wrap:anywhere]">
									<strong>{t('operate.batchOperation.itemsTable.failureReason')}</strong> {row.errorMessage}
								</p>
							) : null
						}
						isFetching={
							isFetching &&
							!isError &&
							!isFetchingPreviousPage &&
							!isFetchingNextPage &&
							(status === 'pending' || items.length > 0)
						}
						emptyState={
							isError || status === 'pending' ? undefined : (
								<EmptyState
									size="sm"
									headingLevel={3}
									icon={<ListChecks aria-hidden />}
									heading={t('operate.batchOperation.ds.itemsTable.emptyHeading')}
									description={t('operate.batchOperation.ds.itemsTable.emptyDescription')}
								/>
							)
						}
						pagination={{
							hasPreviousPage,
							hasNextPage,
							isFetchingPreviousPage,
							isFetchingNextPage,
							isFetchPreviousPageError,
							fetchPreviousPage,
							fetchNextPage,
						}}
						borderless
						className={TABLE_CONTAINER_CLASSES}
						data-testid="batch-items-table"
					/>
				</div>
			)}
		</section>
	);
};

export {BatchItemsTable};
