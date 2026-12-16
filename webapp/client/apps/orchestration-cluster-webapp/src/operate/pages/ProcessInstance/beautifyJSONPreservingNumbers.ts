/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {compactJSON} from '#/operate/shared/Editors/variableJSON';
import {beautifyJSON} from '#/shared/json/beautifyJSON';

function beautifyJSONPreservingNumbers(value: string): string {
	const beautified = beautifyJSON(value);
	return compactJSON(beautified) === compactJSON(value) ? beautified : value;
}

export {beautifyJSONPreservingNumbers};
