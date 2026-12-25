/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useCallback, useMemo, useRef, useState} from 'react';
import {VariableHistoryContext, type VariableHistoryOrigin} from './VariableHistoryContext';

type Props = {
	children: React.ReactNode;
};

const VariableHistoryProvider: React.FC<Props> = ({children}) => {
	const [origin, setOrigin] = useState<VariableHistoryOrigin | null>(null);
	const [previewElementId, setPreviewElementId] = useState<string | null>(null);
	const hoverPreviewRef = useRef<{ownerId: string; elementId: string} | null>(null);
	const focusPreviewRef = useRef<{ownerId: string; elementId: string} | null>(null);
	const [expandedRows, setExpandedRows] = useState<{variableKey: string; rowKeys: string[]} | null>(null);
	const scrollPositionRef = useRef<{variableKey: string; listKey: string; scrollTop: number} | null>(null);
	const setPreviewHover = useCallback((ownerId: string, elementId: string | null) => {
		if (elementId === null && hoverPreviewRef.current?.ownerId !== ownerId) {
			return;
		}
		hoverPreviewRef.current = elementId === null ? null : {ownerId, elementId};
		setPreviewElementId(elementId ?? focusPreviewRef.current?.elementId ?? null);
	}, []);
	const setPreviewFocus = useCallback((ownerId: string, elementId: string | null) => {
		if (elementId === null && focusPreviewRef.current?.ownerId !== ownerId) {
			return;
		}
		focusPreviewRef.current = elementId === null ? null : {ownerId, elementId};
		setPreviewElementId(elementId ?? hoverPreviewRef.current?.elementId ?? null);
	}, []);
	const clearPreview = useCallback(() => {
		hoverPreviewRef.current = null;
		focusPreviewRef.current = null;
		setPreviewElementId(null);
	}, []);
	const value = useMemo(
		() => ({
			origin,
			setOrigin,
			previewElementId,
			setPreviewHover,
			setPreviewFocus,
			clearPreview,
			expandedRows,
			setExpandedRows,
			scrollPositionRef,
		}),
		[origin, previewElementId, setPreviewFocus, setPreviewHover, clearPreview, expandedRows],
	);
	return <VariableHistoryContext value={value}>{children}</VariableHistoryContext>;
};

export {VariableHistoryProvider};
