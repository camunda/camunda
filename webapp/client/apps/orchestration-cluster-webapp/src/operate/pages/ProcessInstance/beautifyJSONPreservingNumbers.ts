/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {beautifyJSON} from '#/shared/json/beautifyJSON';

const JSON_STRING_TOKEN_PATTERN = /"(?:\\.|[^"\\])*"/g;
const JSON_WHITESPACE_PATTERN = /[ \t\r\n]+/g;

function stripWhitespaceOutsideStrings(value: string) {
	return value.replace(
		new RegExp(`${JSON_STRING_TOKEN_PATTERN.source}|${JSON_WHITESPACE_PATTERN.source}`, 'g'),
		(token) => (token.startsWith('"') ? token : ''),
	);
}

function beautifyJSONPreservingNumbers(value: string): string {
	const beautified = beautifyJSON(value);
	return stripWhitespaceOutsideStrings(beautified) === stripWhitespaceOutsideStrings(value) ? beautified : value;
}

export {beautifyJSONPreservingNumbers};
