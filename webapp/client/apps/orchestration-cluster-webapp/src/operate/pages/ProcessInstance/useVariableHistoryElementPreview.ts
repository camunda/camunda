/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useRef} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryElementPreview(elementId: string) {
	const {setPreviewElementId} = useVariableHistoryContext();
	const hoveredElementIdRef = useRef<string | null>(null);
	const focusedElementIdRef = useRef<string | null>(null);

	useEffect(
		() => () => {
			if (hoveredElementIdRef.current === elementId) {
				hoveredElementIdRef.current = null;
			}
			if (focusedElementIdRef.current === elementId) {
				focusedElementIdRef.current = null;
			}
			setPreviewElementId(focusedElementIdRef.current ?? hoveredElementIdRef.current);
		},
		[elementId, setPreviewElementId],
	);

	const syncPreview = () => {
		setPreviewElementId(focusedElementIdRef.current ?? hoveredElementIdRef.current);
	};
	const showOnHover = () => {
		hoveredElementIdRef.current = elementId;
		syncPreview();
	};
	const hideOnHover = () => {
		if (hoveredElementIdRef.current === elementId) {
			hoveredElementIdRef.current = null;
		}
		syncPreview();
	};
	const showOnFocus = () => {
		focusedElementIdRef.current = elementId;
		syncPreview();
	};
	const hideOnFocus = () => {
		if (focusedElementIdRef.current === elementId) {
			focusedElementIdRef.current = null;
		}
		syncPreview();
	};

	return {
		onMouseEnter: showOnHover,
		onMouseLeave: hideOnHover,
		onFocus: showOnFocus,
		onBlur: hideOnFocus,
	};
}

export {useVariableHistoryElementPreview};
