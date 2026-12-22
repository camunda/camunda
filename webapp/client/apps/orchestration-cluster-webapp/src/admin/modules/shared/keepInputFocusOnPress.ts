/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {MouseEvent} from 'react';

function keepInputFocusOnPress(event: MouseEvent) {
	event.preventDefault();
}

function keepInputFocusOnLabelPress(event: MouseEvent) {
	const label = event.target instanceof Element ? event.target.closest('label') : null;
	const control = label?.control;
	if (label && control && !label.contains(control)) {
		event.preventDefault();
		control.focus();
	}
}

export {keepInputFocusOnPress, keepInputFocusOnLabelPress};
