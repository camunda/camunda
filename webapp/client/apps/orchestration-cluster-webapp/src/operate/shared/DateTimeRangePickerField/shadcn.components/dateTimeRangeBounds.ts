/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {isValid, parseISO} from 'date-fns';

const ISO_VALUE = /^\d{4}-\d{2}-\d{2}T/;

const parseDateTimeRangeBound = (isoValue: string | undefined) => {
	if (isoValue === undefined || !ISO_VALUE.test(isoValue)) {
		return undefined;
	}
	const date = parseISO(isoValue);
	return isValid(date) ? date : undefined;
};

const stripUnparseableDateTimeBounds = <
	TValues extends Record<string, string | boolean | undefined>,
	TKey extends keyof TValues,
>(
	values: TValues,
	keys: readonly TKey[],
) => {
	const sanitizedValues = {...values};
	for (const key of keys) {
		const value = sanitizedValues[key];
		if (typeof value === 'string' && parseDateTimeRangeBound(value) === undefined) {
			sanitizedValues[key] = undefined as TValues[TKey];
		}
	}
	return sanitizedValues;
};

export {parseDateTimeRangeBound, stripUnparseableDateTimeBounds};
