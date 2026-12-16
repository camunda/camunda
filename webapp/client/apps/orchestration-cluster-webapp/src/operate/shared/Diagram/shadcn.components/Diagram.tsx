/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import React, {useRef, useEffect, useLayoutEffect, useState, useCallback, useId, useMemo} from 'react';
import {useTranslation} from 'react-i18next';
import {Tooltip, TooltipContent, TooltipTrigger} from '@camunda/design-system';
import {ArrowUpRight} from '@camunda/design-system/icons';
import {createPortal} from 'react-dom';
import {cn} from '#/shared/cn';
import {BpmnJS, type OnElementSelection, type OnElementDoubleClick} from '../BpmnJS';
import type {OverlayData, OverlayEntry} from '../overlayTypes';
import {DiagramControls} from './DiagramControls';
import {DiagramOverlayContext} from '../DiagramOverlayContext';
import {useFullscreen} from '../useFullscreen';
import './diagramConnection.css';

type OnRootChange = (rootElementId: string, getSelectionRootId: (elementId: string) => string | undefined) => void;

const DRILL_DOWN_OVERLAY_TYPE = 'op-drilldown-icon';
const DRILL_DOWN_OVERLAY_POSITION = {top: 4, right: 18};

type DrillDownIconProps = {
	container: HTMLElement;
	isLoading: boolean;
};

function DrillDownIcon({container, isLoading}: DrillDownIconProps) {
	return createPortal(
		<ArrowUpRight
			aria-hidden
			className={cn(
				'op-drilldown-icon text-neutral-foreground-subtle size-3.5',
				isLoading && 'motion-safe:animate-[op-drilldown-pulse_1s_ease-in-out_infinite]',
			)}
		/>,
		container,
	);
}

type SelectedElementOverlayProps = {
	selectedElementRef: SVGElement;
	diagramCanvasRef: React.Ref<Element>;
};

type Props = {
	xml: string;
	selectableElements?: string[];
	selectedElementIds?: string[];
	onElementSelection?: OnElementSelection;
	onRootChange?: OnRootChange;
	overlaysData?: OverlayData[];
	children?: React.ReactNode;
	selectedElementOverlay?: React.ReactElement<SelectedElementOverlayProps> | false;
	highlightedSequenceFlows?: string[];
	highlightedElementIds?: string[];
	nonSelectableNodeTooltipText?: string;
	hasOuterBorderOnSelection?: boolean;
	onElementDoubleClick?: OnElementDoubleClick;
	customElementClasses?: [elementId: string, className: string][];
	historyPreviewElementId?: string | null;
	download?: {xml: string; filename: string};
	onRenderError?: (error: unknown) => void;
	ariaLabel?: string;
};

const useMinimap = (
	diagramCanvasRef: React.RefObject<HTMLDivElement | null>,
	viewerRef: React.RefObject<BpmnJS | null>,
	isDiagramRendered: boolean,
) => {
	const [isMinimapOpen, setIsMinimapOpen] = useState(false);

	const resetMinimap = useCallback(() => {
		setIsMinimapOpen(viewerRef.current?.isMinimapOpen() ?? false);
	}, [viewerRef]);

	useEffect(() => {
		if (isDiagramRendered && diagramCanvasRef.current) {
			const minimap = diagramCanvasRef.current.querySelector('.djs-minimap');
			if (minimap) {
				minimap.setAttribute('aria-hidden', 'true');
			}
		}
	}, [isDiagramRendered, diagramCanvasRef]);

	const handleMinimapToggle = useCallback(() => {
		viewerRef.current?.toggleMinimap();
		setIsMinimapOpen(viewerRef.current?.isMinimapOpen() ?? false);
	}, [viewerRef]);

	return {isMinimapOpen, handleMinimapToggle, resetMinimap};
};

const ARROW_DIRECTIONS: Partial<Record<string, [number, number]>> = {
	ArrowRight: [1, 0],
	ArrowLeft: [-1, 0],
	ArrowDown: [0, 1],
	ArrowUp: [0, -1],
};

function findNearestInDirection(from: SVGElement, candidates: SVGElement[], [dx, dy]: [number, number]) {
	const center = (element: Element) => {
		const {left, top, width, height} = element.getBoundingClientRect();
		return {x: left + width / 2, y: top + height / 2};
	};
	const origin = center(from);

	return candidates.reduce<{element?: SVGElement; score: number}>(
		(best, candidate) => {
			if (candidate === from) {
				return best;
			}
			const {x, y} = center(candidate);
			const along = (x - origin.x) * dx + (y - origin.y) * dy;
			const across = Math.abs((x - origin.x) * dy) + Math.abs((y - origin.y) * dx);
			if (along <= 0 || across > along * 2) {
				return best;
			}
			const score = Math.hypot(along, across);
			return score < best.score ? {element: candidate, score} : best;
		},
		{score: Infinity},
	).element;
}

function getElementTypeKey(type: string | undefined) {
	const name = type?.replace(/^bpmn:/, '');
	return name === undefined ? undefined : name.charAt(0).toLowerCase() + name.slice(1);
}

function Diagram({
	xml,
	selectableElements,
	selectedElementIds,
	onElementSelection,
	onRootChange,
	overlaysData,
	selectedElementOverlay,
	children,
	highlightedSequenceFlows,
	highlightedElementIds,
	nonSelectableNodeTooltipText,
	hasOuterBorderOnSelection = true,
	onElementDoubleClick,
	customElementClasses,
	historyPreviewElementId,
	download,
	onRenderError,
	ariaLabel,
}: Props) {
	const {t} = useTranslation();
	const keyboardHintId = useId();
	const drillDownHintId = useId();
	const diagramCanvasRef = useRef<HTMLDivElement | null>(null);
	const diagramRef = useRef<HTMLDivElement | null>(null);
	const [isDiagramRendered, setIsDiagramRendered] = useState(false);
	const [renderCount, setRenderCount] = useState(0);
	const viewerRef = useRef<BpmnJS | null>(null);
	const renderRunRef = useRef(0);
	const onRenderErrorRef = useRef(onRenderError);
	const handlersRef = useRef({onElementSelection, onRootChange, onElementDoubleClick});
	const renderedXmlRef = useRef<string | null>(null);
	const renderQueueRef = useRef<Promise<void>>(Promise.resolve());
	const [isViewboxChanging, setIsViewboxChanging] = useState(false);
	const [isKeyboardFocused, setIsKeyboardFocused] = useState(false);
	const [tooltipAnchor, setTooltipAnchor] = useState<{x: number; y: number} | null>(null);
	const drillDownOverlaysData = useMemo(
		() =>
			(customElementClasses ?? [])
				.filter(([, className]) => className === 'op-drilldown')
				.map(([elementId]): OverlayData => ({
					type: DRILL_DOWN_OVERLAY_TYPE,
					elementId,
					position: DRILL_DOWN_OVERLAY_POSITION,
					isZoomFixed: true,
				})),
		[customElementClasses],
	);
	const allOverlaysData = useMemo(
		() => [...(overlaysData ?? []), ...drillDownOverlaysData],
		[overlaysData, drillDownOverlaysData],
	);
	const [activeOverlays, setActiveOverlays] = useState<OverlayEntry[]>([]);
	const [selectedElement, setSelectedElement] = useState<SVGGraphicsElement | undefined>(undefined);

	const {isFullscreen, handleFullscreen} = useFullscreen(diagramRef, viewerRef);
	const {isMinimapOpen, handleMinimapToggle, resetMinimap} = useMinimap(diagramCanvasRef, viewerRef, isDiagramRendered);

	const hasUserAdjustedViewRef = useRef(false);
	const hasObservedInitialSizeRef = useRef(false);
	const resizeFrameRef = useRef(0);

	const handleZoomIn = useCallback(() => {
		hasUserAdjustedViewRef.current = true;
		viewerRef.current?.zoomIn();
	}, []);
	const handleZoomOut = useCallback(() => {
		hasUserAdjustedViewRef.current = true;
		viewerRef.current?.zoomOut();
	}, []);
	const handleZoomReset = useCallback(() => {
		hasUserAdjustedViewRef.current = false;
		viewerRef.current?.zoomReset();
	}, []);

	useEffect(() => {
		const container = diagramCanvasRef.current;
		if (container === null || typeof ResizeObserver === 'undefined') {
			return;
		}

		hasObservedInitialSizeRef.current = false;
		const initialSize = container.getBoundingClientRect();
		const observer = new ResizeObserver(([entry]) => {
			const isInitialSize =
				!hasObservedInitialSizeRef.current &&
				entry?.contentRect.width === initialSize.width &&
				entry.contentRect.height === initialSize.height;
			hasObservedInitialSizeRef.current = true;
			if (isInitialSize) {
				return;
			}
			cancelAnimationFrame(resizeFrameRef.current);
			resizeFrameRef.current = requestAnimationFrame(() => {
				if (hasUserAdjustedViewRef.current) {
					viewerRef.current?.notifyResize();
				} else {
					viewerRef.current?.zoomReset();
				}
			});
		});
		observer.observe(container);

		const markAdjusted = () => {
			hasUserAdjustedViewRef.current = true;
		};
		const markDragged = (event: PointerEvent) => {
			if (event.buttons > 0) {
				markAdjusted();
			}
		};
		container.addEventListener('wheel', markAdjusted, {passive: true});
		container.addEventListener('pointermove', markDragged);

		return () => {
			container.removeEventListener('wheel', markAdjusted);
			container.removeEventListener('pointermove', markDragged);
			cancelAnimationFrame(resizeFrameRef.current);
			observer.disconnect();
		};
	}, []);

	const getElementLabel = useCallback(
		(element: Element) => {
			const elementId = element.getAttribute('data-element-id') ?? '';
			const name = viewerRef.current?.getElementName(elementId)?.trim();
			const typeKey = getElementTypeKey(viewerRef.current?.getElementType(elementId));
			const type =
				typeKey === undefined
					? undefined
					: t(`operate.shared.diagram.elementTypes.${typeKey}`, {
							defaultValue: typeKey.replace(/([a-z])([A-Z])/g, '$1 $2').toLowerCase(),
						});
			if (name && type) {
				return t('operate.shared.diagram.elementLabel', {name, type});
			}
			return name || type || '';
		},
		[t],
	);

	useEffect(() => {
		if (!isDiagramRendered || diagramCanvasRef.current === null) {
			return;
		}

		const canvas = diagramCanvasRef.current;
		canvas.querySelector('.djs-container > svg')?.setAttribute('tabindex', '-1');
		canvas
			.querySelectorAll('[role="img"][data-element-id]:not(.op-non-selectable)')
			.forEach((element) => ['role', 'aria-label'].forEach((attribute) => element.removeAttribute(attribute)));

		canvas.querySelectorAll('.op-non-selectable').forEach((element) => {
			['tabindex', 'aria-pressed', 'aria-describedby'].forEach((attribute) => element.removeAttribute(attribute));
			const label = getElementLabel(element);
			if (label === '') {
				['role', 'aria-label'].forEach((attribute) => element.removeAttribute(attribute));
				return;
			}
			element.setAttribute('role', 'img');
			element.setAttribute(
				'aria-label',
				nonSelectableNodeTooltipText === undefined ? label : `${label}, ${nonSelectableNodeTooltipText}`,
			);
		});
	}, [
		isDiagramRendered,
		renderCount,
		selectableElements,
		customElementClasses,
		nonSelectableNodeTooltipText,
		getElementLabel,
	]);

	useEffect(() => {
		if (!isDiagramRendered || diagramCanvasRef.current === null) {
			return;
		}

		const canvas = diagramCanvasRef.current;
		canvas.querySelectorAll('[role="button"]:not(.op-selectable)').forEach((element) => {
			['tabindex', 'role', 'aria-pressed', 'aria-label', 'aria-describedby', 'aria-busy'].forEach((attribute) =>
				element.removeAttribute(attribute),
			);
		});

		const selectable = [...canvas.querySelectorAll<SVGElement>('.op-selectable')];
		const tabStop =
			selectable.find((element) => element === document.activeElement) ??
			selectable.find((element) => element.classList.contains('op-selected')) ??
			selectable[0];
		selectable.forEach((element) => {
			element.setAttribute('tabindex', element === tabStop ? '0' : '-1');
			element.setAttribute('role', 'button');
			element.setAttribute('aria-pressed', String(element.classList.contains('op-selected')));
			const isDrillDown = element.classList.contains('op-drilldown');
			element.setAttribute('aria-describedby', isDrillDown ? `${keyboardHintId} ${drillDownHintId}` : keyboardHintId);
			element.setAttribute('aria-label', getElementLabel(element));
			if (isDrillDown && element.classList.contains('op-drilldown-loading')) {
				element.setAttribute('aria-busy', 'true');
			} else {
				element.removeAttribute('aria-busy');
			}
		});
	}, [
		isDiagramRendered,
		renderCount,
		selectableElements,
		selectedElementIds,
		customElementClasses,
		keyboardHintId,
		drillDownHintId,
		getElementLabel,
	]);

	const handleCanvasKeyDown = useCallback((event: React.KeyboardEvent<HTMLDivElement>) => {
		const target = event.target instanceof Element ? event.target.closest<SVGElement>('.op-selectable') : null;
		if (target === null) {
			return;
		}

		const elementId = target.getAttribute('data-element-id');
		if (event.key === 'Enter' && event.shiftKey && elementId !== null && target.matches('.op-drilldown')) {
			event.preventDefault();
			handlersRef.current.onElementDoubleClick?.(elementId);
			return;
		}

		if (event.key === 'Enter' || event.key === ' ') {
			event.preventDefault();
			target.dispatchEvent(new MouseEvent('click', {bubbles: true, cancelable: true}));
			return;
		}

		const direction = ARROW_DIRECTIONS[event.key];
		if (direction === undefined) {
			return;
		}
		const next = findNearestInDirection(
			target,
			[...event.currentTarget.querySelectorAll<SVGElement>('.op-selectable')],
			direction,
		);
		if (next !== undefined) {
			event.preventDefault();
			const nextId = next.getAttribute('data-element-id');
			if (nextId !== null) {
				viewerRef.current?.revealElement(nextId);
			}
			next.focus();
		}
	}, []);

	const handleCanvasFocus = useCallback((event: React.FocusEvent<HTMLDivElement>) => {
		setIsKeyboardFocused(event.target instanceof Element && event.target.matches(':focus-visible'));
		const target = event.target instanceof Element ? event.target.closest('.op-selectable') : null;
		if (target === null) {
			return;
		}
		event.currentTarget.querySelectorAll('.op-selectable').forEach((element) => {
			element.setAttribute('tabindex', element === target ? '0' : '-1');
		});
		const elementId = target.getAttribute('data-element-id');
		if (elementId !== null) {
			viewerRef.current?.ensureOutline(elementId);
		}
	}, []);

	const handleCanvasPointerOver = useCallback(
		(event: React.PointerEvent<HTMLDivElement>) => {
			const isNonSelectable = event.target instanceof Element && event.target.closest('.op-non-selectable') !== null;
			const container = diagramRef.current;
			if (!isNonSelectable || container === null || nonSelectableNodeTooltipText === undefined) {
				setTooltipAnchor(null);
				return;
			}
			const rect = container.getBoundingClientRect();
			setTooltipAnchor({x: event.clientX - rect.left, y: event.clientY - rect.top});
		},
		[nonSelectableNodeTooltipText],
	);

	const bindHandlers = useCallback((viewer: BpmnJS) => {
		const {onElementSelection, onRootChange, onElementDoubleClick} = handlersRef.current;

		viewer.onElementSelection = undefined;
		viewer.onViewboxChange = undefined;
		viewer.onRootChange = undefined;

		if (onElementSelection !== undefined) {
			viewer.onElementSelection = (elementId, isMultiInstance, clickedElementId) => {
				setSelectedElement(viewer.selectedElement);
				if (clickedElementId === undefined) {
					onElementSelection(elementId, isMultiInstance);
				} else {
					onElementSelection(elementId, isMultiInstance, clickedElementId);
				}
			};
			viewer.onViewboxChange = setIsViewboxChanging;
			viewer.onRootChange = (rootElementId) => {
				const getSelectionRootId = (elementId: string) => viewer.findRootId(elementId);
				onRootChange?.(rootElementId, getSelectionRootId);
			};
		}

		viewer.onElementDoubleClick = onElementDoubleClick;
	}, []);

	const acquireViewer = useCallback(() => {
		if (viewerRef.current === null) {
			const viewer = new BpmnJS({shouldResetStaleSequenceFlows: true});
			viewer.onOverlayChange = setActiveOverlays;
			bindHandlers(viewer);
			viewerRef.current = viewer;
		}

		return viewerRef.current;
	}, [bindHandlers]);

	useLayoutEffect(() => {
		onRenderErrorRef.current = onRenderError;
	});

	useLayoutEffect(() => {
		renderRunRef.current += 1;
		const run = renderRunRef.current;
		if (renderedXmlRef.current !== xml) {
			renderedXmlRef.current = xml;
			setIsDiagramRendered(false);
		}

		acquireViewer();

		// Renders are queued per viewer so a render started while an XML import is pending
		// waits for it and the latest props are the ones applied last.
		const render = renderQueueRef.current.then(async () => {
			if (run !== renderRunRef.current || !diagramCanvasRef.current) {
				return;
			}

			const viewer = acquireViewer();

			try {
				await viewer.render({
					container: diagramCanvasRef.current,
					xml,
					selectableElements,
					selectedElementIds,
					overlaysData: allOverlaysData,
					highlightedSequenceFlows,
					highlightedElementIds,
					nonSelectableNodeTooltipText,
					hasOuterBorderOnSelection,
					customElementClasses,
					historyPreviewElementId,
				});
			} catch (error) {
				// A failed import leaves the viewer holding the broken XML, so every render after it needs a fresh viewer.
				viewer.reset();
				if (viewerRef.current === viewer) {
					viewerRef.current = null;
				}
				if (run === renderRunRef.current) {
					onRenderErrorRef.current?.(error);
				}
				return;
			}

			if (run === renderRunRef.current) {
				setSelectedElement(viewer.selectedElement);
				setIsDiagramRendered(true);
				setRenderCount((count) => count + 1);
				resetMinimap();
			}
		});
		renderQueueRef.current = render.catch(() => undefined);
	}, [
		xml,
		selectableElements,
		selectedElementIds,
		allOverlaysData,
		highlightedSequenceFlows,
		highlightedElementIds,
		nonSelectableNodeTooltipText,
		hasOuterBorderOnSelection,
		resetMinimap,
		customElementClasses,
		acquireViewer,
		historyPreviewElementId,
	]);

	useLayoutEffect(() => {
		handlersRef.current = {onElementSelection, onRootChange, onElementDoubleClick};
		if (viewerRef.current !== null) {
			bindHandlers(viewerRef.current);
		}
	});

	useEffect(() => {
		return () => {
			renderRunRef.current += 1;
			viewerRef.current?.reset();
		};
	}, []);

	return (
		<DiagramOverlayContext.Provider value={activeOverlays}>
			<div
				ref={diagramRef}
				className={cn('bpmn-viewer-theme relative h-full w-full', isFullscreen && 'bg-neutral-background-subtle')}
			>
				<div
					ref={diagramCanvasRef}
					role="region"
					aria-label={ariaLabel ?? t('operate.shared.diagram.label')}
					aria-describedby={keyboardHintId}
					onKeyDown={handleCanvasKeyDown}
					onFocus={handleCanvasFocus}
					onBlur={() => setIsKeyboardFocused(false)}
					onPointerOver={handleCanvasPointerOver}
					onPointerLeave={() => setTooltipAnchor(null)}
					className="absolute top-0 left-0 h-full min-h-[200px] w-full select-none"
				/>
				<span
					id={keyboardHintId}
					className={cn(
						isKeyboardFocused
							? 'bg-neutral-background-default text-neutral-foreground-subtle border-neutral-border-subtle pointer-events-none absolute bottom-4 left-4 z-10 rounded-sm border px-2 py-1 text-xs'
							: 'sr-only',
					)}
				>
					{t('operate.shared.diagram.keyboardHint')}
				</span>
				<span id={drillDownHintId} className="sr-only">
					{t('operate.shared.diagram.drillDownHint')}
				</span>
				{nonSelectableNodeTooltipText !== undefined && (
					<Tooltip
						open={tooltipAnchor !== null}
						onOpenChange={(open) => {
							if (!open) {
								setTooltipAnchor(null);
							}
						}}
					>
						<TooltipTrigger asChild>
							<span
								aria-hidden
								className="pointer-events-none absolute size-0"
								style={{left: tooltipAnchor?.x ?? 0, top: tooltipAnchor?.y ?? 0}}
							/>
						</TooltipTrigger>
						<TooltipContent side="top">{nonSelectableNodeTooltipText}</TooltipContent>
					</Tooltip>
				)}
				{isDiagramRendered &&
					activeOverlays
						.filter(({type}) => type === DRILL_DOWN_OVERLAY_TYPE)
						.map(({container, elementId}) => (
							<DrillDownIcon
								key={elementId}
								container={container}
								isLoading={(customElementClasses ?? []).some(
									([id, className]) => id === elementId && className === 'op-drilldown-loading',
								)}
							/>
						))}
				{isDiagramRendered && (
					<>
						<DiagramControls
							handleZoomIn={handleZoomIn}
							handleZoomOut={handleZoomOut}
							handleZoomReset={handleZoomReset}
							handleFullscreen={handleFullscreen}
							isFullscreen={isFullscreen}
							handleMinimapToggle={handleMinimapToggle}
							isMinimapOpen={isMinimapOpen}
							download={download}
						/>
						{children}
					</>
				)}
				{!isViewboxChanging && React.isValidElement(selectedElementOverlay) && selectedElement !== undefined
					? React.cloneElement(selectedElementOverlay, {
							selectedElementRef: selectedElement,
							diagramCanvasRef,
						})
					: null}
			</div>
		</DiagramOverlayContext.Provider>
	);
}

export {Diagram};
