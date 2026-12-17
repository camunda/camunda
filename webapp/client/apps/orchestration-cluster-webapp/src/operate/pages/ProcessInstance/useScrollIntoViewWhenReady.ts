/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect, useRef} from 'react';

const USER_SCROLL_EVENTS = ['wheel', 'touchstart', 'pointerdown', 'keydown'] as const;

function getScrollContainer(element: HTMLElement): HTMLElement | null {
	const parent = element.parentElement;
	if (parent === null) {
		return null;
	}

	const {overflowY} = getComputedStyle(parent);
	return (overflowY === 'auto' || overflowY === 'scroll') && parent.scrollHeight > parent.clientHeight
		? parent
		: getScrollContainer(parent);
}

function scrollIntoContainerView(element: HTMLElement) {
	const container = getScrollContainer(element);
	if (container === null) {
		return;
	}

	const containerRect = container.getBoundingClientRect();
	const elementRect = element.getBoundingClientRect();
	const tableHead = element.closest('table')?.tHead ?? null;
	const hasStickyHeader = tableHead !== null && getComputedStyle(tableHead).position === 'sticky';
	const stickyHeaderHeight = hasStickyHeader ? tableHead.getBoundingClientRect().height : 0;
	const overflow = elementRect.bottom - containerRect.bottom;
	if (overflow > 0) {
		container.scrollBy({top: Math.min(overflow, elementRect.top - containerRect.top - stickyHeaderHeight)});
	}
}

function useScrollIntoViewWhenReady<T extends HTMLElement>(isReady: boolean, isEnabled = true) {
	const ref = useRef<T>(null);
	const isPending = useRef(true);

	useLayoutEffect(() => {
		if (!isEnabled || !isPending.current) {
			return;
		}

		if (isReady && ref.current !== null) {
			isPending.current = false;
			scrollIntoContainerView(ref.current);
			return;
		}

		const controller = new AbortController();
		const cancel = () => {
			isPending.current = false;
			controller.abort();
		};
		USER_SCROLL_EVENTS.forEach((type) =>
			window.addEventListener(type, cancel, {capture: true, passive: true, signal: controller.signal}),
		);
		return () => controller.abort();
	}, [isReady, isEnabled]);

	return ref;
}

export {useScrollIntoViewWhenReady};
