/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {AgentInstanceDocumentContent} from '@camunda/camunda-api-zod-schemas/8.11';

type DocumentDeliveryTag = 'CONTENT' | 'REFERENCE';

function isNonBlankString(value: unknown): value is string {
	return typeof value === 'string' && value.trim() !== '';
}

/**
 * A handle is malformed when it is not empty and lacks a non-blank string `type` or `id`.
 * An absent or empty handle means that the document has no handle.
 */
function isMalformedHandle(handle: unknown): boolean {
	if (handle === undefined || handle === null) {
		return false;
	}

	if (typeof handle !== 'object' || Array.isArray(handle)) {
		return true;
	}

	const {type, id} = handle as Record<string, unknown>;
	return Object.keys(handle).length > 0 && !(isNonBlankString(type) && isNonBlankString(id));
}

type DocumentHandle = {type: string; id: string};

/**
 * The `type` and `id` that identify the document in the arguments and results of tool calls.
 * A missing, empty or malformed handle gives `null`.
 */
function getDocumentHandle({handle}: AgentInstanceDocumentContent): DocumentHandle | null {
	if (typeof handle !== 'object' || handle === null || Array.isArray(handle)) {
		return null;
	}

	const {type, id} = handle as Record<string, unknown>;
	return isNonBlankString(type) && isNonBlankString(id) ? {type, id} : null;
}

/**
 * An absent or null delivery means `CONTENT`, the meaning of a document block before the field existed.
 * A block with an unknown delivery or a malformed handle gets no tag.
 */
function getDocumentDeliveryTag(block: AgentInstanceDocumentContent): DocumentDeliveryTag | null {
	if (isMalformedHandle(block.handle)) {
		return null;
	}

	const delivery = block.delivery ?? 'CONTENT';

	return delivery === 'CONTENT' || delivery === 'REFERENCE' ? delivery : null;
}

export {getDocumentDeliveryTag, getDocumentHandle};
export type {DocumentDeliveryTag, DocumentHandle};
