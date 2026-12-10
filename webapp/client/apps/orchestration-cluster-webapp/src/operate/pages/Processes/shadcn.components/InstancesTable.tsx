/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OPERATE_PROCESSES_BASE} from '#/shared/operateBase';
import {useEffect, useMemo, useState, type Dispatch, type SetStateAction} from 'react';
import {createPortal} from 'react-dom';
import {createLink, useNavigate} from '@tanstack/react-router';
import {useQuery, useQueryClient} from '@tanstack/react-query';
import {useMachine} from '@xstate/react';
import {useTranslation} from 'react-i18next';
import {
	Alert,
	Button,
	EmptyState as DSEmptyState,
	Link,
	Skeleton,
	Text,
	type DataTableColumn,
} from '@camunda/design-system';
import {FunnelX, ShieldAlert, Workflow} from '@camunda/design-system/icons';
import type {
	BatchOperationItem,
	BatchOperationItemState,
	BatchOperationType,
	ProcessDefinition,
	ProcessInstance,
	ProcessInstanceState,
	QueryBatchOperationItemsRequestBody,
} from '@camunda/camunda-api-zod-schemas/8.11';
import {PanelHeader} from '#/operate/shared/PanelHeader/shadcn.components/PanelHeader';
import {PaginatedSortableTable} from '#/operate/shared/PaginatedSortableTable/shadcn.components/PaginatedSortableTable';
import {StateIcon} from '#/operate/shared/StateIcon/shadcn.components/StateIcon';
import {EmptyState} from '#/operate/components/EmptyState/shadcn.components/EmptyState';
import {ForbiddenError} from '#/shared/errors';
import {getClientConfig} from '#/shared/config/getClientConfig';
import {isSpecificTenant} from '#/operate/shared/utils/isSpecificTenant';
import {formatTimestamp} from '#/operate/shared/utils/formatTimestamp';
import {useProcessInstancesSearch} from '../useProcessInstancesSearch';
import {useProcessInstancesSelection} from '../useProcessInstancesSelection';
import {batchOperationItemsForInstancesQueryOptions} from '../batchOperationItems.queries';
import {DEFAULT_SORT, type ProcessesSearch} from '../processesFilter';
import {processBulkOperationMachine} from '../processBulkOperationMachine';
import {useDiagramXml} from '../useDiagramXml';
import {getElementName} from '../getElementName';
import type {BatchModificationScope} from '../useBatchModificationStatistics';
import {BatchModificationFooter} from './BatchModificationFooter';
import {InstanceOperations} from './InstanceOperations';
import {MoveHelperDialog} from './MoveHelperDialog';
import type {ProcessDefinitionSelection} from './processDefinitionSelection';
import type {ProcessesMode, ProcessesNavigationBlocker} from './processesMode';
import {ProcessBulkActionDialog} from './ProcessBulkActionDialog';
import {useProcessBulkActions} from './useProcessBulkActions';
import type {MigrationScope} from '../getMigrationFilter';
import {useMoveBatchAction} from './useMoveBatchAction';

type Props = {
	search: ProcessesSearch;
	mode?: ProcessesMode;
	navigationBlocker?: ProcessesNavigationBlocker;
	processDefinitionSelection: ProcessDefinitionSelection;
	isDefinitionSelectionPlaceholder?: boolean;
	selectedTargetElementId?: string;
	footerContainer?: HTMLElement | null;
	onMigrationEnter: (source: ProcessDefinition, scope: MigrationScope) => void;
	onClearFilters?: () => void;
	onEnterMode?: () => void;
	onExitMode?: () => void;
	onSelectionScopeChange?: Dispatch<SetStateAction<BatchModificationScope | null>>;
};

const TABLE_CONTAINER_CLASSES = [
	// Row hover and the ghost icon button hover share a background, so the button needs a stronger one.
	'[&_[data-slot=icon-button]:hover:not(:disabled)]:bg-[var(--neutral-background-strong)]!',
	'[&_td:last-child:not(:first-child)]:sticky [&_td:last-child:not(:first-child)]:right-0 [&_td:last-child:not(:first-child)]:z-[1] [&_td:last-child:not(:first-child)]:bg-[var(--neutral-background-subtle)] [&_td:last-child:not(:first-child)]:shadow-[inset_1px_0_0_var(--border)]',
	'[&_tr:hover:not(:has([role=checkbox][aria-checked=true]))_td:last-child:not(:first-child)]:bg-[var(--neutral-background-medium)] [&_tr:has([role=checkbox][aria-checked=true])_td:last-child:not(:first-child)]:bg-[linear-gradient(var(--accent-background-subtle),var(--accent-background-subtle))]',
	'[&_th:last-child:not(:first-child)]:sticky [&_th:last-child:not(:first-child)]:right-0 [&_th:last-child:not(:first-child)]:z-10 [&_th:last-child:not(:first-child)]:bg-[var(--neutral-background-medium)] [&_th:last-child:not(:first-child)]:shadow-[inset_1px_0_0_var(--border),inset_0_-1px_0_var(--border)]!',
].join(' ');

const OPERATION_STATE_ORDER: BatchOperationItemState[] = ['FAILED', 'ACTIVE', 'CANCELED', 'SKIPPED', 'COMPLETED'];
const ACTIVE_ITEMS_REFETCH_INTERVAL_MS = 5000;

const TableLink: React.FC<React.ComponentProps<'a'>> = (props) => <Link {...props} />;
const InstanceLink = createLink(TableLink);

const STATE_LABEL_KEYS = {
	ACTIVE: 'operate.processes.filters.active',
	INCIDENT: 'operate.processes.filters.incidents',
	SUSPENDED: 'operate.processes.filters.suspended',
	COMPLETED: 'operate.processes.filters.completed',
	TERMINATED: 'operate.processes.filters.canceled',
} as const;

function getDisplayState(instance: ProcessInstance): ProcessInstanceState | 'INCIDENT' {
	if (instance.state === 'SUSPENDED') {
		return 'SUSPENDED';
	}
	return instance.hasIncident ? 'INCIDENT' : instance.state;
}

function getFailuresByInstance(items: BatchOperationItem[]) {
	return items
		.filter((item) => item.state === 'FAILED')
		.reduce((failuresByInstance, item) => {
			if (item.processInstanceKey === null) {
				return failuresByInstance;
			}
			const errors = failuresByInstance.get(item.processInstanceKey) ?? [];
			failuresByInstance.set(item.processInstanceKey, [...errors, item.errorMessage]);
			return failuresByInstance;
		}, new Map<string, (string | null)[]>());
}

function getOperationStatesByInstance(items: BatchOperationItem[]) {
	const statesByInstance = new Map<string, Set<BatchOperationItemState>>();
	for (const item of items) {
		if (item.processInstanceKey === null) {
			continue;
		}
		const states = statesByInstance.get(item.processInstanceKey) ?? new Set<BatchOperationItemState>();
		states.add(item.state);
		statesByInstance.set(item.processInstanceKey, states);
	}

	return new Map(
		[...statesByInstance].map(([processInstanceKey, states]) => [
			processInstanceKey,
			OPERATION_STATE_ORDER.filter((state) => states.has(state)).join(', '),
		]),
	);
}

function getActiveOperationsByInstance(items: BatchOperationItem[]) {
	return items.reduce((operationsByInstance, item) => {
		if (item.processInstanceKey === null) {
			return operationsByInstance;
		}
		const operations = operationsByInstance.get(item.processInstanceKey) ?? [];
		operationsByInstance.set(item.processInstanceKey, [...operations, item.operationType]);
		return operationsByInstance;
	}, new Map<string, BatchOperationType[]>());
}

const NO_INSTANCES: ProcessInstance[] = [];

function selectOperationItems({items}: {items: BatchOperationItem[]}) {
	return {states: getOperationStatesByInstance(items), failures: getFailuresByInstance(items)};
}

const InstancesTable: React.FC<Props> = ({
	search,
	mode = 'list',
	navigationBlocker,
	processDefinitionSelection,
	isDefinitionSelectionPlaceholder = false,
	selectedTargetElementId,
	footerContainer,
	onMigrationEnter,
	onClearFilters,
	onEnterMode,
	onExitMode,
	onSelectionScopeChange,
}) => {
	const {t} = useTranslation();
	const {
		processInstances: loadedInstances,
		totalCount: loadedTotalCount,
		hasMoreTotalItems: loadedHasMoreTotalItems,
		status,
		error,
		refetch,
		isFetching,
		isPlaceholderData,
		isFetchingPreviousPage,
		hasPreviousPage: loadedHasPreviousPage,
		fetchPreviousPage,
		isFetchingNextPage,
		hasNextPage: loadedHasNextPage,
		fetchNextPage,
	} = useProcessInstancesSearch(search, mode !== 'batch-modification');
	const isError = status === 'error';
	const processInstances = isError ? NO_INSTANCES : loadedInstances;
	const totalCount = isError ? 0 : loadedTotalCount;
	const hasMoreTotalItems = !isError && loadedHasMoreTotalItems;
	const hasPreviousPage = !isError && loadedHasPreviousPage;
	const hasNextPage = !isError && loadedHasNextPage;
	// The overlay covers the first load and filter or sort changes, where the rows on screen are
	// missing or stale. A background poll refetches the same key and must not dim the table.
	const isRefreshing =
		isFetching && (status === 'pending' || isPlaceholderData) && !isFetchingPreviousPage && !isFetchingNextPage;
	const selection = useProcessInstancesSelection(search, processInstances, totalCount, hasMoreTotalItems);
	const queryClient = useQueryClient();
	const navigate = useNavigate();
	const [operation, send] = useMachine(processBulkOperationMachine, {
		input: {queryClient, navigate, batchOperationRoute: '/operate/batch-operations/$batchOperationKey'},
	});
	const [modification, sendModification] = useMachine(processBulkOperationMachine, {
		input: {queryClient, navigate, batchOperationRoute: '/operate/batch-operations/$batchOperationKey'},
	});
	const isSubmitting = operation.matches('submitting') || modification.matches('submitting');
	const {acceptedKey, acceptedIdentity} = operation.context;
	const {reset, filterIdentity} = selection;
	const modificationFilter = selection.getModificationFilter();
	const selectionFilterKey = JSON.stringify(selection.getModificationStatisticsFilter());
	const selectionFilter = useMemo(
		() => JSON.parse(selectionFilterKey) as ReturnType<typeof selection.getModificationStatisticsFilter>,
		[selectionFilterKey],
	);
	const scopeIdentity = JSON.stringify({filter: selectionFilter, selectedCount: selection.selectedCount});
	useEffect(() => {
		onSelectionScopeChange?.((previous) =>
			previous !== null && JSON.stringify(previous) === scopeIdentity
				? previous
				: {filter: selectionFilter, selectedCount: selection.selectedCount},
		);
	}, [selectionFilter, selection.selectedCount, scopeIdentity, onSelectionScopeChange]);
	const definitionKey =
		processDefinitionSelection?.kind === 'single-version'
			? processDefinitionSelection.definition.processDefinitionKey
			: undefined;
	const {data: diagramData} = useDiagramXml(definitionKey);
	const [modeDefinition, setModeDefinition] = useState<ProcessDefinition | null>(null);
	const isDefinitionChanged = modeDefinition === null || modeDefinition.processDefinitionKey !== definitionKey;
	const exitMode = () => {
		setModeDefinition(null);
		onExitMode?.();
	};
	useEffect(() => {
		if (acceptedKey !== null && acceptedIdentity === filterIdentity) {
			reset();
		}
	}, [acceptedKey, acceptedIdentity, filterIdentity, reset]);
	const moveAction = useMoveBatchAction({
		mode,
		isSubmitting,
		selection,
		processDefinitionSelection,
		sourceElementId: search.elementId,
		onEnter: () => {
			setModeDefinition(
				processDefinitionSelection?.kind === 'single-version' ? processDefinitionSelection.definition : null,
			);
			onEnterMode?.();
		},
	});
	const bulkActions = useProcessBulkActions({
		selection,
		isSubmitting,
		onSubmit: (action) =>
			send({type: 'submit', action, body: selection.getRequest(action), filterIdentity: selection.filterIdentity}),
		migration: {search, processDefinitionSelection, isDefinitionSelectionPlaceholder, onEnter: onMigrationEnter},
		mode,
		moveAction: onEnterMode ? moveAction : undefined,
	});
	const canSelect = status === 'success' && !isPlaceholderData && !isSubmitting;

	// Truthiness, as on Carbon, so an empty key from a hand-edited URL behaves like no filter at all.
	const batchOperationKey = search.batchOperationKey || undefined;
	const isOperationStateColumnVisible = batchOperationKey !== undefined;
	const processInstanceKeys = useMemo(
		() => processInstances.map((instance) => instance.processInstanceKey),
		[processInstances],
	);
	const operationItemsRequestBody = {
		filter: {
			batchOperationKey: batchOperationKey === undefined ? undefined : {$eq: batchOperationKey},
			processInstanceKey: {$in: processInstanceKeys},
		},
		page: {limit: processInstanceKeys.length},
	} satisfies QueryBatchOperationItemsRequestBody;
	const {
		data: operationItems,
		isLoading: areOperationItemsLoading,
		isError: isOperationItemsError,
	} = useQuery({
		...batchOperationItemsForInstancesQueryOptions(operationItemsRequestBody),
		enabled: isOperationStateColumnVisible && processInstanceKeys.length > 0,
		select: selectOperationItems,
		refetchInterval: (query) =>
			query.state.data?.items.some(({state}) => state === 'ACTIVE') ? ACTIVE_ITEMS_REFETCH_INTERVAL_MS : false,
	});
	const activeOperationItemsRequestBody = {
		filter: {
			processInstanceKey: {$in: processInstanceKeys},
			state: {$eq: 'ACTIVE'},
		},
	} satisfies QueryBatchOperationItemsRequestBody;
	const {data: activeOperationsByInstance} = useQuery({
		...batchOperationItemsForInstancesQueryOptions(activeOperationItemsRequestBody),
		enabled: processInstanceKeys.length > 0,
		select: ({items}) => getActiveOperationsByInstance(items),
		refetchInterval: (query) => ((query.state.data?.items.length ?? 0) > 0 ? ACTIVE_ITEMS_REFETCH_INTERVAL_MS : false),
	});

	const isTenantColumnVisible =
		getClientConfig().deployment.isMultiTenancyEnabled && !isSpecificTenant(search.tenantId);
	const hasVersionTags = processInstances.some(({processDefinitionVersionTag}) => Boolean(processDefinitionVersionTag));
	const hasBusinessIds = processInstances.some(({businessId}) => Boolean(businessId));
	// End date is only meaningful once the list can contain finished instances.
	const listHasFinishedInstances = search.canceled || search.completed;

	const columns = useMemo<Array<DataTableColumn<ProcessInstance> & {id: string}>>(
		() => [
			{
				id: 'processDefinitionName',
				enableSorting: true,
				header: t('operate.processes.instancesTable.name'),
				cell: ({row}) => (
					<div className="flex items-center gap-2">
						<StateIcon state={getDisplayState(row.original)} size={20} />
						<span className="sr-only">{t(STATE_LABEL_KEYS[getDisplayState(row.original)])}</span>
						<span>{row.original.processDefinitionName ?? row.original.processDefinitionId}</span>
					</div>
				),
			},
			...(isOperationStateColumnVisible
				? [
						{
							id: 'instanceOperationState',
							header: t('operate.processes.ds.instancesTable.operationState'),
							cell: ({row}) =>
								areOperationItemsLoading ? (
									<Skeleton className="h-4 w-24" />
								) : isOperationItemsError ? (
									t('operate.shared.errorMessage.message')
								) : (
									(operationItems?.states.get(row.original.processInstanceKey) ?? '--')
								),
						} satisfies DataTableColumn<ProcessInstance>,
					]
				: []),
			{
				id: 'processInstanceKey',
				enableSorting: true,
				header: t('operate.processes.ds.instancesTable.processInstanceKey'),
				cell: ({row}) => (
					<InstanceLink
						to={`${OPERATE_PROCESSES_BASE}/$processInstanceId` as const}
						params={{processInstanceId: row.original.processInstanceKey}}
						title={t('operate.processes.instancesTable.viewInstance', {key: row.original.processInstanceKey})}
						aria-label={t('operate.processes.instancesTable.viewInstance', {key: row.original.processInstanceKey})}
					>
						{row.original.processInstanceKey}
					</InstanceLink>
				),
			},
			{
				id: 'processDefinitionVersion',
				enableSorting: true,
				header: t('operate.processes.instancesTable.version'),
				cell: ({row}) => row.original.processDefinitionVersion,
			},
			...(hasVersionTags
				? [
						{
							id: 'versionTag',
							header: t('operate.processes.ds.instancesTable.versionTag'),
							cell: ({row}) => row.original.processDefinitionVersionTag ?? '--',
						} satisfies DataTableColumn<ProcessInstance>,
					]
				: []),
			...(hasBusinessIds
				? [
						{
							id: 'businessId',
							enableSorting: true,
							header: t('operate.processes.instancesTable.businessId'),
							cell: ({row}) => row.original.businessId ?? '--',
						} satisfies DataTableColumn<ProcessInstance>,
					]
				: []),
			...(isTenantColumnVisible
				? [
						{
							id: 'tenantId',
							enableSorting: true,
							header: t('operate.processes.instancesTable.tenant'),
							cell: ({row}) => row.original.tenantId,
						} satisfies DataTableColumn<ProcessInstance>,
					]
				: []),
			{
				id: 'startDate',
				enableSorting: true,
				header: t('operate.processes.ds.instancesTable.startDate'),
				cell: ({row}) => formatTimestamp(row.original.startDate),
			},
			{
				id: 'endDate',
				enableSorting: listHasFinishedInstances,
				header: t('operate.processes.ds.instancesTable.endDate'),
				cell: ({row}) => formatTimestamp(row.original.endDate),
			},
			{
				id: 'parentProcessInstanceKey',
				enableSorting: true,
				header: t('operate.processes.ds.instancesTable.parentProcessInstanceKey'),
				cell: ({row}) =>
					row.original.parentProcessInstanceKey ? (
						<InstanceLink
							to={`${OPERATE_PROCESSES_BASE}/$processInstanceId` as const}
							params={{processInstanceId: row.original.parentProcessInstanceKey}}
							title={t('operate.processes.instancesTable.viewParentInstance', {
								key: row.original.parentProcessInstanceKey,
							})}
							aria-label={t('operate.processes.instancesTable.viewParentInstance', {
								key: row.original.parentProcessInstanceKey,
							})}
						>
							{row.original.parentProcessInstanceKey}
						</InstanceLink>
					) : (
						t('operate.processes.instancesTable.none')
					),
			},
			{
				id: 'operations',
				header: t('operate.processes.instancesTable.operations.header'),
				cell: ({row}) => (
					<InstanceOperations
						processInstance={row.original}
						activeOperations={activeOperationsByInstance?.get(row.original.processInstanceKey) ?? []}
					/>
				),
			},
		],
		[
			t,
			isOperationStateColumnVisible,
			areOperationItemsLoading,
			isOperationItemsError,
			operationItems,
			hasVersionTags,
			hasBusinessIds,
			isTenantColumnVisible,
			listHasFinishedInstances,
			activeOperationsByInstance,
		],
	);

	const hasStateFilter = search.active || search.incidents || search.completed || search.canceled || search.suspended;
	const clearFiltersButton =
		onClearFilters === undefined ? undefined : (
			<Button size="sm" onClick={onClearFilters}>
				{t('operate.shared.ds.clearFilters')}
			</Button>
		);
	const emptyState = isError ? (
		error instanceof ForbiddenError ? (
			<EmptyState
				icon={<ShieldAlert aria-hidden />}
				heading={t('forbiddenPageTitle')}
				description={t('forbiddenPageDesc')}
				button={{label: t('errorGenericErrorPageButtonLabel'), onClick: () => void refetch()}}
			/>
		) : (
			<Alert
				variant="destructive"
				title={t('operate.processes.instancesTable.errorTitle')}
				description={t('operate.processes.instancesTable.errorDescription')}
				className="text-left"
			>
				<Button variant="secondary" size="sm" onClick={() => void refetch()}>
					{t('errorGenericErrorPageButtonLabel')}
				</Button>
			</Alert>
		)
	) : !hasStateFilter ? (
		<DSEmptyState
			size="sm"
			headingLevel={3}
			icon={<FunnelX aria-hidden />}
			heading={t('operate.processes.ds.instancesTable.emptyNoStateHeading')}
			description={t('operate.processes.ds.instancesTable.emptyAdditionalInfo')}
			action={clearFiltersButton}
		/>
	) : onClearFilters === undefined && mode === 'list' ? (
		<DSEmptyState
			size="sm"
			headingLevel={3}
			icon={<Workflow aria-hidden />}
			heading={t('operate.processes.ds.instancesTable.emptyDefaultHeading')}
			description={t('operate.processes.ds.instancesTable.emptyDefaultDescription')}
		/>
	) : (
		<DSEmptyState
			size="sm"
			headingLevel={3}
			icon={<FunnelX aria-hidden />}
			heading={t('operate.processes.ds.instancesTable.emptyMessage')}
			description={t('operate.processes.ds.instancesTable.emptyFilteredDescription')}
			action={clearFiltersButton}
		/>
	);

	return (
		<section className="flex h-full flex-col" aria-label={t('operate.processes.ds.instancesTable.panelLabel')}>
			{areOperationItemsLoading && (
				<span className="sr-only" role="status" aria-live="polite">
					{t('operate.processes.ds.instancesTable.operationStateLoading')}
				</span>
			)}
			<PanelHeader
				title={t('operate.processes.ds.instancesTable.title')}
				count={totalCount}
				hasMoreTotalItems={hasMoreTotalItems}
			/>
			<PaginatedSortableTable<ProcessInstance>
				columns={columns}
				rows={processInstances}
				rowKey={(row) => row.processInstanceKey}
				ariaLabel={t('operate.processes.instancesTable.tableLabel')}
				defaultSort={DEFAULT_SORT[0]}
				expansion={
					isOperationStateColumnVisible
						? (row) => {
								const failures = operationItems?.failures.get(row.processInstanceKey);
								return failures === undefined ? null : (
									<Text as="p" variant="body-sm" className="m-0 whitespace-pre-wrap [overflow-wrap:anywhere]">
										<strong>{t('operate.processes.instancesTable.failureDetails')}</strong>{' '}
										{failures.map((error) => error ?? t('operate.processes.instancesTable.operationFailed')).join('\n')}
									</Text>
								);
							}
						: undefined
				}
				expandRowLabel={t('operate.processes.ds.instancesTable.expandFailure')}
				collapseRowLabel={t('operate.processes.ds.instancesTable.collapseFailure')}
				isFetching={isRefreshing}
				emptyState={emptyState}
				selectionType="checkbox"
				selectAllLabel={t('operate.processes.ds.toolbar.selectAll')}
				selectRowLabel={(key) => t('operate.processes.toolbar.selectRow', {key})}
				checkIsAllSelected={() => selection.isAllSelected}
				checkIsIndeterminate={() => !selection.isAllSelected && selection.selectedCount > 0}
				checkIsRowSelected={selection.isSelected}
				selectedCount={selection.selectedCount}
				onSelectAll={() => {
					if (canSelect && totalCount > 0) {
						selection.selectAll();
					}
				}}
				onSelect={(key) => {
					if (canSelect) {
						selection.toggle(key);
					}
				}}
				onReset={selection.reset}
				batchActions={bulkActions.batchActions}
				selectionCountLabel={bulkActions.selectionCountLabel}
				batchActionsLabel={t('operate.processes.toolbar.bulkActionsLabel')}
				batchActionsCancelLabel={t('operate.processes.toolbar.discard')}
				pagination={{
					hasPreviousPage: hasPreviousPage && !isRefreshing,
					hasNextPage: hasNextPage && !isRefreshing,
					isFetchingPreviousPage,
					isFetchingNextPage,
					fetchPreviousPage,
					fetchNextPage,
				}}
				borderless
				className={TABLE_CONTAINER_CLASSES}
			/>
			<ProcessBulkActionDialog {...bulkActions.dialogProps} />
			{bulkActions.migrationHelper}
			{onEnterMode && <MoveHelperDialog {...moveAction.helperProps} />}
			{mode === 'batch-modification' &&
				processDefinitionSelection &&
				onExitMode &&
				navigationBlocker &&
				footerContainer &&
				createPortal(
					<BatchModificationFooter
						blocker={navigationBlocker}
						scope={{filter: selectionFilter, selectedCount: selection.selectedCount}}
						hasActiveScope={modificationFilter !== null}
						processDefinitionSelection={processDefinitionSelection}
						isDefinitionChanged={isDefinitionChanged}
						sourceElementId={search.elementId}
						targetElementId={selectedTargetElementId}
						sourceLabel={getElementName({businessObjects: diagramData?.businessObjects, elementId: search.elementId})}
						targetLabel={getElementName({
							businessObjects: diagramData?.businessObjects,
							elementId: selectedTargetElementId,
						})}
						onExit={exitMode}
						onSubmit={(moveInstruction) => {
							if (
								selection.selectedCount < 1 ||
								modificationFilter === null ||
								modeDefinition === null ||
								isDefinitionChanged
							) {
								return;
							}
							exitMode();
							sendModification({
								type: 'submit',
								action: 'modify',
								body: {
									filter: {...modificationFilter, tenantId: {$eq: modeDefinition.tenantId}},
									moveInstructions: [moveInstruction],
								},
								filterIdentity,
							});
						}}
					/>,
					footerContainer,
				)}
		</section>
	);
};

export {InstancesTable};
