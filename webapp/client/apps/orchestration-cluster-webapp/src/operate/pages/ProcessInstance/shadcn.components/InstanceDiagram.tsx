/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useContext, useEffect, useMemo, useRef, useState} from 'react';
import {useNavigate, useRouter} from '@tanstack/react-router';
import {useTranslation} from 'react-i18next';
import {useQueryClient} from '@tanstack/react-query';
import kebabCase from 'lodash/kebabCase';
import {Alert, Button} from '@camunda/design-system';
import {ForbiddenError} from '#/shared/errors';
import {notificationsStore} from '#/shared/notifications/notifications.store';
import {Diagram} from '#/operate/shared/Diagram/shadcn.components/Diagram';
import {DiagramShell} from '#/operate/shared/DiagramShell/shadcn.components/DiagramShell';
import {isInstanceRunning} from '#/operate/shared/utils/processInstance';
import {useDiagramXml} from '#/operate/pages/Processes/useDiagramXml';
import {useProcessInstanceWaitStateStatistics} from '../processInstance.queries';
import {useProcessInstancePage} from '../useProcessInstancePage';
import {processInstanceSearchSchema} from '../processInstanceSearch';
import {
	useInstanceDiagramData,
	elementDrilldownQuery,
	calledProcessQuery,
	calledDecisionQuery,
} from '../instanceDiagram.queries';
import {useInstanceDiagramOverlays} from '../useInstanceDiagramOverlays';
import {useProcessInstanceModification} from '../useProcessInstanceModification';
import {useInstanceDiagramModification} from '../useInstanceDiagramModification';
import {InstanceHistoryContext} from '../useInstanceHistory';
import {VariableHistoryContext} from '../useVariableHistoryContext';
import './variableHistoryPreview.css';
import {InstanceDiagramOverlays} from './InstanceDiagramOverlays';
import {anchorStateOverlaysToCorners} from '#/operate/shared/StateOverlay/shadcn.components/anchorStateOverlaysToCorners';
import {ModificationDropdown} from './ModificationDropdown';

const InstanceDiagram: React.FC = () => {
	const {processInstanceId, processInstance, selection} = useProcessInstancePage();
	const history = useContext(InstanceHistoryContext);
	const historyPreviewElementId = useContext(VariableHistoryContext)?.previewElementId ?? null;
	const isExecutionCountVisible = history?.executionCount ?? false;
	const {t} = useTranslation();
	const {
		isModificationModeEnabled,
		state: modificationState,
		dispatch: dispatchModification,
	} = useProcessInstanceModification();
	const navigate = useNavigate();
	const router = useRouter();
	const queryClient = useQueryClient();
	const [pendingDrillDownElementId, setPendingDrillDownElementId] = useState<string | null>(null);
	const [failedXml, setFailedXml] = useState<string>();
	const drillDownVersion = useRef(0);
	const previousInstanceId = useRef(processInstanceId);
	const currentInstanceId = useRef<string | null>(processInstanceId);
	const selectedElementId = selection.anchorElementId ?? selection.elementId;
	const previousSelection = useRef({elementId: selectedElementId, elementInstanceKey: selection.elementInstanceKey});

	useEffect(() => {
		if (
			previousSelection.current.elementId !== selectedElementId ||
			previousSelection.current.elementInstanceKey !== selection.elementInstanceKey
		) {
			drillDownVersion.current++;
			setPendingDrillDownElementId(null);
		}
		previousSelection.current = {elementId: selectedElementId, elementInstanceKey: selection.elementInstanceKey};
	}, [selectedElementId, selection.elementInstanceKey]);

	const {
		data: diagram,
		isPending: isXmlPending,
		isError: isXmlError,
		error: xmlError,
		isFetching: isXmlFetching,
		refetch: refetchXml,
	} = useDiagramXml(processInstance.processDefinitionKey);
	const rootElement = diagram?.diagramModel?.rootElement;
	const hasDiagram =
		diagram?.xml !== '' &&
		rootElement !== undefined &&
		'diagrams' in rootElement &&
		Array.isArray(rootElement.diagrams) &&
		rootElement.diagrams.some(({plane}) => plane);
	const {statistics, sequenceFlows, agents} = useInstanceDiagramData(processInstance, hasDiagram);
	const {data: waitStates} = useProcessInstanceWaitStateStatistics(processInstance);
	const isRunning = isInstanceRunning(processInstance);
	const selectableElements = useMemo(() => statistics.data?.map(({elementId}) => elementId) ?? [], [statistics.data]);
	const selectedElementIds = useMemo(() => (selectedElementId ? [selectedElementId] : undefined), [selectedElementId]);
	const highlightedElementIds = useMemo(
		() => statistics.data?.filter(({completed}) => completed > 0).map(({elementId}) => elementId),
		[statistics.data],
	);
	const highlightedSequenceFlows = useMemo(() => {
		const completedElements = new Set(highlightedElementIds);
		const compensationAssociations = Object.values(diagram?.diagramModel?.elementsById ?? {})
			.filter(
				({$type, targetRef}) =>
					$type === 'bpmn:Association' && targetRef?.isForCompensation && completedElements.has(targetRef.id),
			)
			.map(({id}) => id);
		return [...new Set([...(sequenceFlows.data?.map(({elementId}) => elementId) ?? []), ...compensationAssociations])];
	}, [diagram?.diagramModel, highlightedElementIds, sequenceFlows.data]);
	const customElementClasses = useMemo<[string, string][]>(() => {
		if (isModificationModeEnabled || !diagram) {
			return [];
		}
		const drilldownElements: [string, string][] = Object.entries(diagram.businessObjects)
			.filter(([, businessObject]) => ['bpmn:CallActivity', 'bpmn:BusinessRuleTask'].includes(businessObject.$type))
			.map(([elementId]) => [elementId, 'op-drilldown']);
		if (pendingDrillDownElementId) {
			drilldownElements.push([pendingDrillDownElementId, 'op-drilldown-loading']);
		}
		if (historyPreviewElementId !== null) {
			drilldownElements.push([historyPreviewElementId, 'op-history-preview']);
		}
		return drilldownElements;
	}, [diagram, isModificationModeEnabled, pendingDrillDownElementId, historyPreviewElementId]);

	const clearSelection = useCallback(
		(shouldClear?: (elementId?: string) => boolean) => {
			drillDownVersion.current++;
			setPendingDrillDownElementId(null);
			void navigate({
				to: '.',
				search: (current) => {
					if (shouldClear && !shouldClear(current.anchorElementId ?? current.elementId)) {
						return current;
					}
					return {
						...current,
						elementId: undefined,
						elementInstanceKey: undefined,
						anchorElementId: undefined,
						isMultiInstanceBody: undefined,
						isPlaceholder: undefined,
					};
				},
				replace: true,
			});
		},
		[navigate],
	);

	useEffect(() => {
		currentInstanceId.current = processInstanceId;
		if (previousInstanceId.current !== processInstanceId) {
			clearSelection();
		}
		previousInstanceId.current = processInstanceId;
		return () => {
			currentInstanceId.current = null;
		};
	}, [clearSelection, processInstanceId]);

	const selectElement = (elementId: string, isMultiInstanceBody?: boolean) => {
		drillDownVersion.current++;
		setPendingDrillDownElementId(null);
		void navigate({
			to: '.',
			search: (current) => ({
				...current,
				elementId,
				elementInstanceKey: undefined,
				anchorElementId: undefined,
				isMultiInstanceBody: isMultiInstanceBody || undefined,
				isPlaceholder: undefined,
			}),
			replace: true,
		});
	};

	const {
		runningInstancesByElement,
		modificationsByElement,
		modificationBadges,
		modifiableElements,
		finishMovingToken,
		handleModificationElementSelection,
	} = useInstanceDiagramModification({
		businessObjects: diagram?.businessObjects,
		statistics: statistics.data,
		selectElement,
		clearSelection,
	});
	const overlaysData = useInstanceDiagramOverlays({
		statistics: statistics.data,
		waitStates: isRunning ? waitStates : undefined,
		agents: agents.data,
		businessObjects: diagram?.businessObjects,
		processDefinitionId: processInstance.processDefinitionId,
		isModificationModeEnabled,
		isExecutionCountVisible,
		modificationBadges,
	});
	const anchoredOverlaysData = useMemo(() => anchorStateOverlaysToCorners(overlaysData), [overlaysData]);

	const handleDrillDown = async (elementId: string) => {
		if (isModificationModeEnabled || pendingDrillDownElementId !== null) {
			return;
		}
		const elementType = diagram?.businessObjects[elementId]?.$type;
		if (elementType !== 'bpmn:CallActivity' && elementType !== 'bpmn:BusinessRuleTask') {
			return;
		}
		const instancePathname = router.buildLocation({
			to: '/operate-preview/processes/$processInstanceId',
			params: {processInstanceId},
			search: {},
		}).pathname;
		const isCurrentInstanceRoute = () => {
			const currentPathname = router.parseLocation(router.history.location).pathname;
			return currentPathname === instancePathname || currentPathname.startsWith(`${instancePathname}/`);
		};
		if (!isCurrentInstanceRoute()) {
			return;
		}
		const pathname = router.history.location.pathname;
		const version = ++drillDownVersion.current;
		const isCurrentDrillDown = () => {
			if (
				!isCurrentInstanceRoute() ||
				router.history.location.pathname !== pathname ||
				currentInstanceId.current !== processInstanceId ||
				drillDownVersion.current !== version
			) {
				return false;
			}
			const currentSearch = processInstanceSearchSchema.parse(router.state.location.search);
			return (
				(currentSearch.anchorElementId ?? currentSearch.elementId) === selectedElementId &&
				currentSearch.elementInstanceKey === selection.elementInstanceKey
			);
		};
		setPendingDrillDownElementId(elementId);
		try {
			const element = await queryClient.fetchQuery(elementDrilldownQuery(processInstanceId, elementId));
			if (!isCurrentDrillDown()) {
				return;
			}
			const elementInstance = element.items[0];
			if (element.page.totalItems !== 1 || !elementInstance) {
				return;
			}
			const elementInstanceKey = elementInstance.elementInstanceKey;
			if (elementType === 'bpmn:CallActivity') {
				const called = await queryClient.fetchQuery(calledProcessQuery(elementInstanceKey));
				if (!isCurrentDrillDown()) {
					return;
				}
				const calledInstance = called.items[0];
				if (called.page.totalItems === 1 && calledInstance) {
					await navigate({
						to: '/operate-preview/processes/$processInstanceId/details',
						params: {processInstanceId: calledInstance.processInstanceKey},
						search: {},
					});
				}
			} else {
				const called = await queryClient.fetchQuery(calledDecisionQuery(elementInstanceKey));
				if (!isCurrentDrillDown()) {
					return;
				}
				const calledDecision = called.items[0];
				if (called.page.totalItems === 1 && calledDecision) {
					await navigate({
						to: '/operate-preview/decisions/$decisionInstanceId',
						params: {decisionInstanceId: calledDecision.decisionEvaluationInstanceKey},
					});
				}
			}
		} catch {
			if (!isCurrentDrillDown()) {
				return;
			}
			notificationsStore.displayNotification({
				kind: 'error',
				title: t(
					elementType === 'bpmn:CallActivity'
						? 'operate.processInstance.diagram.calledProcessError'
						: 'operate.processInstance.diagram.calledDecisionError',
				),
				isDismissable: true,
				autoRemove: false,
			});
		} finally {
			if (currentInstanceId.current === processInstanceId && drillDownVersion.current === version) {
				setPendingDrillDownElementId(null);
			}
		}
	};

	const status =
		isXmlPending || (isXmlFetching && diagram === undefined)
			? 'loading'
			: xmlError instanceof ForbiddenError
				? 'forbidden'
				: isXmlError || (failedXml !== undefined && failedXml === diagram?.xml)
					? 'error'
					: !hasDiagram
						? 'empty'
						: 'content';

	const shellProps =
		status === 'empty'
			? ({
					status,
					emptyMessage: {
						heading: t('operate.processInstance.diagram.noDiagram'),
						description: t('operate.processInstance.ds.diagram.noDiagramDescription'),
					},
				} as const)
			: ({status} as const);

	const banner =
		modificationState.status === 'moving-token'
			? {
					text: t('operate.processInstance.modification.selectTarget'),
					onDiscard: () => finishMovingToken(),
				}
			: modificationState.status === 'adding-token'
				? {
						text: t('operate.processInstance.modification.selectParentScope'),
						onDiscard: () => dispatchModification({type: 'finishAddingToken'}),
					}
				: undefined;

	return (
		<section aria-label={t('operate.processInstance.diagram.panelLabel')} className="flex h-full min-h-0 flex-col">
			{banner !== undefined && diagram !== undefined && (
				<Alert
					variant="info"
					description={
						<div className="flex items-center justify-between gap-2">
							<span>{banner.text}</span>
							<Button variant="ghost" size="sm" onClick={banner.onDiscard}>
								{t('operate.processInstance.modification.discard')}
							</Button>
						</div>
					}
				/>
			)}
			<DiagramShell {...shellProps} onRetry={isXmlError ? () => void refetchXml() : undefined}>
				{diagram && hasDiagram && (
					<Diagram
						key={processInstanceId}
						xml={diagram.xml}
						download={{
							xml: diagram.xml,
							filename: `${kebabCase(processInstance.processDefinitionName ?? processInstance.processDefinitionId)}_v${processInstance.processDefinitionVersion}.bpmn`,
						}}
						selectableElements={isModificationModeEnabled ? modifiableElements : selectableElements}
						selectedElementIds={selectedElementIds}
						onElementSelection={(elementId, isMultiInstance, clickedElementId) => {
							if (isModificationModeEnabled) {
								handleModificationElementSelection(elementId, isMultiInstance);
								return;
							}
							if (elementId) {
								selectElement(elementId, isMultiInstance);
							} else if (clickedElementId && selectedElementIds?.includes(clickedElementId)) {
								selectElement(
									clickedElementId,
									diagram.businessObjects[clickedElementId]?.loopCharacteristics?.$type ===
										'bpmn:MultiInstanceLoopCharacteristics',
								);
							} else {
								clearSelection();
							}
						}}
						onRootChange={(rootElementId, getSelectionRootId) => {
							clearSelection((elementId) => elementId !== undefined && rootElementId !== getSelectionRootId(elementId));
						}}
						overlaysData={anchoredOverlaysData}
						selectedElementOverlay={
							isModificationModeEnabled && (
								<ModificationDropdown
									businessObjects={diagram.businessObjects}
									statistics={statistics.data}
									runningInstancesByElement={runningInstancesByElement}
									modificationsByElement={modificationsByElement}
								/>
							)
						}
						nonSelectableNodeTooltipText={
							isModificationModeEnabled ? t('operate.processInstance.diagram.notModifiable') : undefined
						}
						hasOuterBorderOnSelection={
							!isModificationModeEnabled ||
							(!selection.elementInstanceKey &&
								(selection.elementId === undefined ? 0 : (runningInstancesByElement[selection.elementId] ?? 0)) > 1)
						}
						highlightedSequenceFlows={highlightedSequenceFlows}
						highlightedElementIds={highlightedElementIds}
						customElementClasses={customElementClasses}
						onElementDoubleClick={(elementId) => void handleDrillDown(elementId)}
						onRenderError={() => setFailedXml(diagram.xml)}
					>
						<InstanceDiagramOverlays businessObjects={diagram.businessObjects} />
					</Diagram>
				)}
			</DiagramShell>
		</section>
	);
};

export {InstanceDiagram};
