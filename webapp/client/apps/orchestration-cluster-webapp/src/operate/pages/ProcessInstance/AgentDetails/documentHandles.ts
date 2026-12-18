/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {AgentInstanceMessageContent, AgentInstanceToolCall} from '@camunda/camunda-api-zod-schemas/8.11';
import {toDocumentInfo, type DocumentInfo} from '#/operate/shared/Documents/documentInfo';
import {getDocumentHandle, type DocumentHandle} from './documentDelivery';

type HandleDocument = DocumentHandle & {document: DocumentInfo};
type DocumentMark = {offset: number; document: DocumentInfo};

const KNOWN_DELIVERIES = ['CONTENT', 'REFERENCE'];

/**
 * The handles of the document blocks of one history item, with their documents.
 * A block without a valid handle, or with a delivery that is not known, has no mark to find.
 */
function collectDocumentHandles(content: AgentInstanceMessageContent[]): HandleDocument[] {
	return content.flatMap((block) => {
		if (block.contentType !== 'DOCUMENT' || !KNOWN_DELIVERIES.includes(block.delivery ?? 'CONTENT')) {
			return [];
		}

		const handle = getDocumentHandle(block);
		return handle === null ? [] : [{...handle, document: toDocumentInfo(block.documentReference)}];
	});
}

/**
 * The handles of the documents that a tool call got in its arguments, with their documents.
 */
function collectArgumentHandles(argumentDocuments: AgentInstanceToolCall['argumentDocuments']): HandleDocument[] {
	return (argumentDocuments ?? []).map(({handle, documentReference}) => ({
		type: handle.type,
		id: handle.id,
		document: toDocumentInfo(documentReference),
	}));
}

type ObjectFrame = {
	kind: 'object';
	offset: number;
	state: 'key' | 'colon' | 'value' | 'done';
	key: string | null;
	type?: string;
	id?: string;
};
type ArrayFrame = {kind: 'array'};

function decodeString(token: string): string {
	try {
		const value: unknown = JSON.parse(token);
		return typeof value === 'string' ? value : token;
	} catch {
		return token;
	}
}

function endOfString(text: string, start: number): number {
	for (let index = start + 1; index < text.length; index++) {
		if (text[index] === '\\') {
			index++;
		} else if (text[index] === '"') {
			return index + 1;
		}
	}

	return text.length;
}

/**
 * The JSON objects that have a string `type` and a string `id`, with the offset of their `{`.
 * It scans the text and never throws, so that it also reads JSON that is cut off or invalid.
 */
function findHandleObjects(text: string): {offset: number; type: string; id: string}[] {
	const stack: (ObjectFrame | ArrayFrame)[] = [];
	const found: {offset: number; type: string; id: string}[] = [];
	let index = 0;

	while (index < text.length) {
		const character = text[index];
		const frame = stack.at(-1);

		if (character === '"') {
			const end = endOfString(text, index);
			if (frame?.kind === 'object') {
				const value = decodeString(text.slice(index, end));
				if (frame.state === 'key') {
					frame.key = value;
					frame.state = 'colon';
				} else if (frame.state === 'value') {
					if (frame.key === 'type') {
						frame.type = value;
					} else if (frame.key === 'id') {
						frame.id = value;
					}
					frame.state = 'done';
				}
			}
			index = end;
			continue;
		}

		if (character === '{') {
			stack.push({kind: 'object', offset: index, state: 'key', key: null});
		} else if (character === '[') {
			stack.push({kind: 'array'});
		} else if (character === '}' || character === ']') {
			const closed = stack.pop();
			if (closed?.kind === 'object' && closed.type !== undefined && closed.id !== undefined) {
				found.push({offset: closed.offset, type: closed.type, id: closed.id});
			}
		} else if (frame?.kind === 'object') {
			if (character === ':' && frame.state === 'colon') {
				frame.state = 'value';
			} else if (character === ',') {
				frame.state = 'key';
			}
		}

		index++;
	}

	return found;
}

/**
 * The objects of the text that carry the `type` and the `id` of a handle. Only these two values
 * identify a document: an object with the same `id` and another `type` is not the document.
 */
function findDocumentMarks(text: string, handles: HandleDocument[]): DocumentMark[] {
	if (handles.length === 0) {
		return [];
	}

	return findHandleObjects(text).flatMap(({offset, type, id}) => {
		const match = handles.find((handle) => handle.type === type && handle.id === id);
		return match === undefined ? [] : [{offset, document: match.document}];
	});
}

export {collectArgumentHandles, collectDocumentHandles, findDocumentMarks, findHandleObjects};
export type {HandleDocument};
