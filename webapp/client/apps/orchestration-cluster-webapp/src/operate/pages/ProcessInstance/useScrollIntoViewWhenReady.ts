/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';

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
	const stickyHeaderHeight = container.querySelector('thead')?.getBoundingClientRect().height ?? 0;
	const overflow = elementRect.bottom - containerRect.bottom;
	if (overflow > 0) {
		container.scrollBy({top: Math.min(overflow, elementRect.top - containerRect.top - stickyHeaderHeight)});
	}
}

function useScrollIntoViewWhenReady<T extends HTMLElement>(isReady: boolean) {
	const ref = useRef<T>(null);
	const hasScrolledRef = useRef(false);

	useEffect(() => {
		const element = ref.current;
		if (!isReady || element === null || hasScrolledRef.current) {
			return;
		}

		hasScrolledRef.current = true;
		const observer = new ResizeObserver(() => scrollIntoContainerView(element));
		const stop = () => {
			observer.disconnect();
			USER_SCROLL_EVENTS.forEach((type) => window.removeEventListener(type, stop, true));
		};
		observer.observe(element);
		USER_SCROLL_EVENTS.forEach((type) => window.addEventListener(type, stop, {capture: true, passive: true}));
		return stop;
	}, [isReady]);

	return ref;
}

export {useScrollIntoViewWhenReady};
