/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

const LINE_HEIGHT_PX = 20;
const MIN_LINES = 3;
const MAX_LINES = 16;

function getDiffEditorHeight(previousText: string, newText: string): string {
	const lines = Math.max(previousText.split('\n').length, newText.split('\n').length);
	return `${Math.min(Math.max(lines, MIN_LINES), MAX_LINES) * LINE_HEIGHT_PX}px`;
}

export {getDiffEditorHeight};
