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
	const returnFocusToRef = useRef<string | null>(null);
	const [origin, setOrigin] = useState<VariableHistoryOrigin | null>(null);
	const [previewElementId, setPreviewElementId] = useState<string | null>(null);
	const hoverPreviewRef = useRef<{ownerId: string; elementId: string} | null>(null);
	const focusPreviewRef = useRef<{ownerId: string; elementId: string} | null>(null);
	const [expandedRows, setExpandedRows] = useState<{variableKey: string; rowKeys: string[]} | null>(null);
	const scrollPositionRef = useRef<{variableKey: string; listKey: string; scrollTop: number} | null>(null);
	const syncPreview = useCallback(() => {
		setPreviewElementId(focusPreviewRef.current?.elementId ?? hoverPreviewRef.current?.elementId ?? null);
	}, []);
	const setPreviewHover = useCallback(
		(ownerId: string, elementId: string | null) => {
			if (elementId === null) {
				if (hoverPreviewRef.current?.ownerId === ownerId) {
					hoverPreviewRef.current = null;
				}
			} else {
				hoverPreviewRef.current = {ownerId, elementId};
			}
			syncPreview();
		},
		[syncPreview],
	);
	const setPreviewFocus = useCallback(
		(ownerId: string, elementId: string | null) => {
			if (elementId === null) {
				if (focusPreviewRef.current?.ownerId === ownerId) {
					focusPreviewRef.current = null;
				}
			} else {
				focusPreviewRef.current = {ownerId, elementId};
			}
			syncPreview();
		},
		[syncPreview],
	);
	const clearPreview = useCallback(() => {
		hoverPreviewRef.current = null;
		focusPreviewRef.current = null;
		setPreviewElementId(null);
	}, []);
	const value = useMemo(
		() => ({
			returnFocusToRef,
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
