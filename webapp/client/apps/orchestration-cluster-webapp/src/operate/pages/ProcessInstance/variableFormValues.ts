/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {Decorator} from 'final-form';

type NewVariableFormValues = {
	id: string;
	name?: string;
	value?: string;
};

type VariableFormValues = {
	name?: string;
	value?: string;
	variableKey?: string;
	newVariables?: NewVariableFormValues[];
} & {[key: `#${string}`]: string};

const keepValueRegisteredBetweenEditors: Decorator<VariableFormValues>[] = [
	(form) => form.registerField('value', () => {}, {}),
];

export {keepValueRegisteredBetweenEditors};
export type {NewVariableFormValues, VariableFormValues};
