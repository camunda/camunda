/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {describe, expect, it} from 'vitest';
import {createDocumentContent, createDocumentReference} from '#/shared-test-modules/api-mocks/documents';
import {collectArgumentHandles, collectDocumentHandles, findDocumentMarks, findHandleObjects} from './documentHandles';

const DRIVE_HANDLE = {type: 'drive', id: 'file-1'};

describe('collectDocumentHandles', () => {
	it('should collect the handle of each document block with a content or reference delivery', () => {
		const handles = collectDocumentHandles([
			{contentType: 'TEXT', text: 'Done'},
			createDocumentContent({handle: DRIVE_HANDLE, metadata: {fileName: 'a.pdf'}}),
			createDocumentContent({
				delivery: 'REFERENCE',
				handle: {type: 'drive', id: 'file-2'},
				metadata: {fileName: 'b.pdf'},
			}),
		]);

		expect(handles.map(({type, id, document}) => [type, id, document.fileName])).toEqual([
			['drive', 'file-1', 'a.pdf'],
			['drive', 'file-2', 'b.pdf'],
		]);
	});

	it('should skip a document block with an unknown delivery and read a null delivery as content', () => {
		const handles = collectDocumentHandles([
			createDocumentContent({delivery: 'FUTURE_DELIVERY', handle: DRIVE_HANDLE, metadata: {fileName: 'a.pdf'}}),
			createDocumentContent({delivery: null, handle: {type: 'drive', id: 'file-2'}, metadata: {fileName: 'b.pdf'}}),
		]);

		expect(handles.map(({document}) => document.fileName)).toEqual(['b.pdf']);
	});

	it.for([
		['no handle', undefined],
		['a null handle', null],
		['an empty handle', {}],
		['a handle without an id', {type: 'drive'}],
		['a handle with a blank type', {type: ' ', id: 'file-1'}],
		['a handle with a number as id', {type: 'drive', id: 1}],
		['an array as handle', [DRIVE_HANDLE]],
		['a string as handle', 'drive/file-1'],
	] as const)('should skip a document block with %s', ([, handle]) => {
		expect(collectDocumentHandles([createDocumentContent({handle})])).toEqual([]);
	});

	it('should not read a handle from a JSON block', () => {
		expect(collectDocumentHandles([{contentType: 'OBJECT', object: DRIVE_HANDLE}])).toEqual([]);
	});
});

describe('collectArgumentHandles', () => {
	it('should collect the handle and the document of each argument document', () => {
		const handles = collectArgumentHandles([
			{handle: DRIVE_HANDLE, documentReference: createDocumentReference({metadata: {fileName: 'a.pdf'}})},
			{
				handle: {type: 'drive', id: 'file-2'},
				documentReference: createDocumentReference({metadata: {fileName: 'b.pdf'}}),
			},
		]);

		expect(handles.map(({type, id, document}) => [type, id, document.fileName])).toEqual([
			['drive', 'file-1', 'a.pdf'],
			['drive', 'file-2', 'b.pdf'],
		]);
	});

	it('should collect nothing without argument documents', () => {
		expect(collectArgumentHandles(undefined)).toEqual([]);
		expect(collectArgumentHandles([])).toEqual([]);
	});
});

describe('findHandleObjects', () => {
	it('should find each object with a string type and id, at the offset of its opening brace', () => {
		const text = JSON.stringify({file: {id: 'file-1', type: 'drive'}, list: [{type: 'a', id: 'b'}]}, null, 2);

		expect(findHandleObjects(text)).toEqual([
			{offset: text.indexOf('{', 1), type: 'drive', id: 'file-1'},
			{offset: text.lastIndexOf('{'), type: 'a', id: 'b'},
		]);
	});

	it('should find the type and id of an object that has other members, also nested ones', () => {
		const text = '{"type":"drive","meta":{"id":"inner"},"id":"file-1","extra":[1,null,true]}';

		expect(findHandleObjects(text)).toEqual([{offset: 0, type: 'drive', id: 'file-1'}]);
	});

	it('should ignore objects without a string type or id', () => {
		expect(
			findHandleObjects('[{"type":"drive"},{"id":"file-1"},{"type":1,"id":"x"},{"type":{"a":1},"id":"x"}]'),
		).toEqual([]);
	});

	it('should read escaped strings and braces inside strings', () => {
		const text = JSON.stringify({text: '{"type":"drive","id":"file-1"}', file: {type: 'dri"ve', id: 'a\\b{'}});

		expect(findHandleObjects(text)).toEqual([{offset: text.lastIndexOf('{"type":"dri'), type: 'dri"ve', id: 'a\\b{'}]);
	});

	it.for([
		['text that is not JSON', 'Hello } ] " world'],
		['JSON that is cut off', '{"a":{"type":"drive","id":"fi'],
	] as const)('should not throw for %s', ([, text]) => {
		expect(findHandleObjects(text)).toEqual([]);
	});
});

describe('findDocumentMarks', () => {
	const handles = collectDocumentHandles([
		createDocumentContent({handle: DRIVE_HANDLE, metadata: {fileName: 'a.pdf'}}),
	]);

	it('should find the objects with the type and id of a handle', () => {
		const text = JSON.stringify({file: DRIVE_HANDLE, other: {type: 'drive', id: 'file-2'}}, null, 2);

		const marks = findDocumentMarks(text, handles);

		expect(marks.map(({offset, document}) => [offset, document.fileName])).toEqual([[text.indexOf('{', 1), 'a.pdf']]);
	});

	it('should not find an object with the id of a handle and another type', () => {
		expect(findDocumentMarks(JSON.stringify({file: {type: 'other', id: 'file-1'}}), handles)).toEqual([]);
	});

	it('should find nothing without handles', () => {
		expect(findDocumentMarks(JSON.stringify(DRIVE_HANDLE), [])).toEqual([]);
	});
});
