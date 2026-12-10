/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useId} from 'react';
import {useVariableHistoryContext} from './useVariableHistoryContext';

function useVariableHistoryElementPreview(elementId: string) {
	const {setPreviewHover, setPreviewFocus} = useVariableHistoryContext();
	const ownerId = useId();

	useEffect(
		() => () => {
			setPreviewHover(ownerId, null);
			setPreviewFocus(ownerId, null);
		},
		[ownerId, setPreviewFocus, setPreviewHover],
	);

	const showOnHover = () => {
		setPreviewHover(ownerId, elementId);
	};
	const hideOnHover = () => {
		setPreviewHover(ownerId, null);
	};
	const showOnFocus = () => {
		setPreviewFocus(ownerId, elementId);
	};
	const hideOnFocus = () => {
		setPreviewFocus(ownerId, null);
	};

	return {
		onMouseEnter: showOnHover,
		onMouseLeave: hideOnHover,
		onFocus: showOnFocus,
		onBlur: hideOnFocus,
	};
}

export {useVariableHistoryElementPreview};
