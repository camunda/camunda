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
	const isPreviewing = useRef(false);

	useEffect(
		() => () => {
			if (isPreviewing.current) {
				setPreviewElementId(null);
			}
		},
		[setPreviewElementId],
	);

	const show = () => {
		isPreviewing.current = true;
		setPreviewElementId(elementId);
	};
	const hide = () => {
		isPreviewing.current = false;
		setPreviewElementId(null);
	};

	return {onMouseEnter: show, onMouseLeave: hide, onFocus: show, onBlur: hide};
}

export {useVariableHistoryElementPreview};
