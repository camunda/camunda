/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useEffect, useLayoutEffect, useMemo, useRef, useState} from 'react';
import {Button, DataTable, useC4Dictionary, type DataTableColumn} from '@camunda/design-system';
import {ChevronDown, ChevronRight} from '@camunda/design-system/icons';
import {cn} from '#/shared/cn';
import {ExpandableListSkeletonRow} from '#/operate/pages/Dashboard/shadcn.components/ExpandableListSkeletonRow';
import {ExpansionRefreshTokenProvider} from '#/operate/pages/Dashboard/shadcn.components/ExpansionRefreshTokenContext';
import type {ExpandableListVariantProps} from '#/operate/pages/Dashboard/shadcn.components/ExpandableList.types';

type DisplayRow =
	| {
			kind: 'row';
			id: string;
			content: React.ReactNode;
			expansionContent: React.ReactNode;
			isExpanded: boolean;
			onToggle: (id: string) => void;
			onToggleFocus: (id: string) => void;
			onScopeFocus: (scope: 'row', rowId: string, focusIndex: number) => void;
			expandRowLabel: string;
			collapseRowLabel: string;
	  }
	| {
			kind: 'detail';
			parentId: string;
			refreshVersion: number;
			expansionStartVersion: number;
			refreshSessionId: string;
			content: React.ReactNode;
			onDetailFocus: (parentId: string, focusIndex: number, focusKey: string | null) => void;
			onDetailContentChange: () => void;
	  }
	| {kind: 'skeleton'; id: string; testId: string; label: string};

type FocusTarget =
	| {kind: 'toggle'; rowId: string}
	| {kind: 'scope'; scope: 'row'; rowId: string; focusIndex: number}
	| {kind: 'detail'; parentId: string; focusIndex: number; focusKey: string | null};

function getFocusableElements(container: HTMLElement) {
	return Array.from(
		container.querySelectorAll<HTMLElement>('a,button,input,textarea,select,[tabindex]:not([tabindex="-1"])'),
	);
}

function getDisplayRowId(displayRow: DisplayRow): string {
	if (displayRow.kind === 'row') {
		return `row-${displayRow.id}`;
	}

	if (displayRow.kind === 'detail') {
		return `detail-${displayRow.parentId}`;
	}

	return displayRow.id;
}

const nativeExpansionCell: DataTableColumn<DisplayRow>['cell'] = ({row: displayRow}) => {
	const data = displayRow.original;

	if (data.kind === 'detail') {
		return (
			<div
				data-row-kind="detail"
				data-dashboard-detail-parent-id={data.parentId}
				className="bg-neutral-background-medium -mx-3 px-4 py-4"
				onFocusCapture={(event) => {
					const target = event.target;
					if (!(target instanceof HTMLElement)) {
						return;
					}

					const focusIndex = getFocusableElements(event.currentTarget).indexOf(target);
					if (focusIndex >= 0) {
						data.onDetailFocus(data.parentId, focusIndex, target.dataset.focusKey ?? null);
					}
				}}
			>
				<ExpansionRefreshTokenProvider
					value={{
						refreshToken: data.refreshVersion,
						expansionStartToken: data.expansionStartVersion,
						refreshSessionId: data.refreshSessionId,
						onDetailContentChange: data.onDetailContentChange,
					}}
				>
					{data.content}
				</ExpansionRefreshTokenProvider>
			</div>
		);
	}

	if (data.kind === 'skeleton') {
		return <ExpandableListSkeletonRow testId={data.testId} label={data.label} />;
	}

	return (
		<div className="flex items-center gap-2">
			{data.expansionContent !== null ? (
				<Button
					type="button"
					variant="ghost"
					size="icon-sm"
					aria-expanded={data.isExpanded}
					aria-label={data.isExpanded ? data.collapseRowLabel : data.expandRowLabel}
					data-dashboard-toggle-row-id={data.id}
					onClick={() => data.onToggle(data.id)}
					onFocus={() => data.onToggleFocus(data.id)}
				>
					{data.isExpanded ? <ChevronDown aria-hidden /> : <ChevronRight aria-hidden />}
				</Button>
			) : (
				<div aria-hidden className="size-8 shrink-0" />
			)}
			<div
				data-dashboard-focus-scope={`row-${data.id}`}
				className="min-w-0 flex-1"
				onFocusCapture={(event) => {
					const target = event.target;
					if (!(target instanceof HTMLElement)) {
						return;
					}

					const scopeElement = event.currentTarget;
					const focusIndex = getFocusableElements(scopeElement).indexOf(target);
					if (focusIndex >= 0) {
						data.onScopeFocus('row', data.id, focusIndex);
					}
				}}
			>
				{data.content}
			</div>
		</div>
	);
};

const NativeExpansionCell: React.FC<ExpandableListVariantProps> = ({
	header,
	rows,
	renderExpansion,
	refreshToken,
	refreshSessionId,
	isPending,
	isFetchingNextPage,
	isFetchingPreviousPage,
	loadingNextPage,
	loadingPreviousPage,
}) => {
	const {t} = useC4Dictionary();
	const [expandedIds, setExpandedIds] = useState<ReadonlySet<string>>(new Set());
	const [focusedTarget, setFocusedTarget] = useState<FocusTarget | null>(null);
	const [expansionStartTokenByRowId, setExpansionStartTokenByRowId] = useState<Record<string, number>>({});
	const containerRef = useRef<HTMLDivElement | null>(null);
	const expandRowLabel = t('dataTable.expandRow');
	const collapseRowLabel = t('dataTable.collapseRow');
	const setFocusedToggle = useCallback((id: string) => {
		setFocusedTarget({kind: 'toggle', rowId: id});
	}, []);
	const setFocusedScope = useCallback((scope: 'row', rowId: string, focusIndex: number) => {
		setFocusedTarget({kind: 'scope', scope, rowId, focusIndex});
	}, []);

	const setFocusedDetail = useCallback((parentId: string, focusIndex: number, focusKey: string | null) => {
		setFocusedTarget({kind: 'detail', parentId, focusIndex, focusKey});
	}, []);

	const [detailContentVersion, setDetailContentVersion] = useState(0);
	const notifyDetailContentChange = useCallback(() => {
		setDetailContentVersion((current) => current + 1);
	}, []);

	const toggle = useCallback(
		(id: string) => {
			setExpandedIds((current) => {
				const next = new Set(current);
				if (next.has(id)) {
					next.delete(id);
					setExpansionStartTokenByRowId((tokens) => {
						const {[id]: _removedToken, ...remainingTokens} = tokens;
						return remainingTokens;
					});
				} else {
					next.add(id);
					setExpansionStartTokenByRowId((tokens) => ({...tokens, [id]: refreshToken}));
				}
				return next;
			});
		},
		[refreshToken],
	);

	const displayRows: DisplayRow[] = [];

	if (isFetchingPreviousPage) {
		displayRows.push({
			kind: 'skeleton',
			id: '__skeleton-previous',
			testId: loadingPreviousPage.testId,
			label: loadingPreviousPage.label,
		});
	}

	for (const row of rows) {
		const expansionContent = renderExpansion(row);
		const isExpanded = expandedIds.has(row.id);

		displayRows.push({
			kind: 'row',
			id: row.id,
			content: row.content,
			expansionContent,
			isExpanded,
			onToggle: toggle,
			onToggleFocus: setFocusedToggle,
			onScopeFocus: setFocusedScope,
			expandRowLabel,
			collapseRowLabel,
		});

		if (isExpanded && expansionContent !== null) {
			displayRows.push({
				kind: 'detail',
				parentId: row.id,
				refreshVersion: refreshToken,
				expansionStartVersion: expansionStartTokenByRowId[row.id] ?? refreshToken,
				refreshSessionId,
				content: expansionContent,
				onDetailFocus: setFocusedDetail,
				onDetailContentChange: notifyDetailContentChange,
			});
		}
	}

	if (isFetchingNextPage) {
		displayRows.push({
			kind: 'skeleton',
			id: '__skeleton-next',
			testId: loadingNextPage.testId,
			label: loadingNextPage.label,
		});
	}

	const columns = useMemo<DataTableColumn<DisplayRow>[]>(
		() => [
			{
				id: 'content',
				header,
				cell: nativeExpansionCell,
			},
		],
		[header],
	);

	useLayoutEffect(() => {
		const container = containerRef.current;
		if (focusedTarget === null || container === null || document.activeElement !== document.body) {
			return;
		}

		const rowId = focusedTarget.kind === 'detail' ? focusedTarget.parentId : focusedTarget.rowId;
		const escapedRowId = CSS.escape(rowId);
		const rowScopeElement = container.querySelector<HTMLElement>(`[data-dashboard-focus-scope="row-${escapedRowId}"]`);
		const rowFocusableElements = rowScopeElement ? getFocusableElements(rowScopeElement) : [];

		if (focusedTarget.kind === 'scope') {
			rowFocusableElements.at(focusedTarget.focusIndex)?.focus();
			return;
		}

		const toggleElement = container.querySelector<HTMLButtonElement>(
			`button[data-dashboard-toggle-row-id="${escapedRowId}"]`,
		);
		const candidates: Array<HTMLElement | null | undefined> = [];

		if (focusedTarget.kind === 'detail') {
			const detailElement = container.querySelector<HTMLElement>(`[data-dashboard-detail-parent-id="${escapedRowId}"]`);
			const detailFocusableElements = detailElement ? getFocusableElements(detailElement) : [];
			candidates.push(
				focusedTarget.focusKey === null
					? null
					: detailElement?.querySelector<HTMLElement>(`[data-focus-key="${CSS.escape(focusedTarget.focusKey)}"]`),
				detailFocusableElements.at(Math.min(focusedTarget.focusIndex, detailFocusableElements.length - 1)),
			);
		}

		candidates.push(toggleElement, rowFocusableElements[0]);
		candidates.find((candidate) => candidate !== null && candidate !== undefined)?.focus();
	}, [
		focusedTarget,
		rows,
		expandedIds,
		refreshToken,
		isFetchingNextPage,
		isFetchingPreviousPage,
		detailContentVersion,
	]);

	useEffect(() => {
		const handlePointerDown = (event: PointerEvent) => {
			const target = event.target;
			if (target instanceof Node && containerRef.current !== null && !containerRef.current.contains(target)) {
				setFocusedTarget(null);
			}
		};

		window.addEventListener('pointerdown', handlePointerDown, {capture: true});
		return () => window.removeEventListener('pointerdown', handlePointerDown, {capture: true});
	}, []);

	return (
		<div
			ref={containerRef}
			onBlurCapture={(event) => {
				const currentTarget = event.currentTarget;
				const nextTarget = event.relatedTarget;
				if (nextTarget instanceof Node && currentTarget.contains(nextTarget)) {
					return;
				}

				if (nextTarget !== null) {
					setFocusedTarget(null);
					return;
				}

				queueMicrotask(() => {
					if (document.hasFocus()) {
						return;
					}

					const activeElement = document.activeElement;
					if (!(activeElement instanceof Node) || !currentTarget.contains(activeElement)) {
						setFocusedTarget(null);
					}
				});
			}}
			onMouseDownCapture={(event) => {
				const target = event.target;
				if (
					target instanceof HTMLElement &&
					target.closest('a,button,input,textarea,select,[tabindex]:not([tabindex="-1"])') === null
				) {
					setFocusedTarget(null);
				}
			}}
			className={cn(
				'contents',
				'[&_[data-slot=table]]:table-fixed',
				'[&_[data-slot=table-container]]:overflow-visible!',
				'[&_[data-slot=table-container]]:rounded-none! [&_[data-slot=table-container]]:border-0! [&_[data-slot=table-container]]:shadow-none!',
				'[&_[data-slot=table-header]]:sticky [&_[data-slot=table-header]]:top-0 [&_[data-slot=table-header]]:z-10',
				// See `ComposedCell`'s equivalent comment: the DS `<TableRow>`'s
				// `border-b` row divider gets its color from the same `.c4-ui *`
				// reset that `ExpandableList`'s outer border relied on, and is
				// subject to the same Chromium invalidation bug on remount.
				'[&_[data-slot=table-row]]:border-b-[var(--border)]',
			)}
		>
			<DataTable<DisplayRow>
				size="sm"
				columns={columns}
				data={displayRows}
				aria-label={header}
				getRowId={getDisplayRowId}
				loading={isPending}
			/>
		</div>
	);
};

export {NativeExpansionCell};
