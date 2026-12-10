/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {forwardRef} from 'react';
import {Field} from 'react-final-form';
import {DatePickerInput} from '@carbon/react';
import {isValid} from 'date-fns';
import i18n from 'i18next';
import {parseDate} from '#/operate/shared/utils/parseDate';

type Props = {
	type: 'from' | 'to';
	id: string;
	labelText: string;
	autoFocus?: boolean;
};

const validateDate = (value: string | undefined) => {
	if (!value) {
		return undefined;
	}
	const match = /^(\d{4})-(\d{1,2})-(\d{1,2})$/.exec(value);
	const isCompleteDate =
		match !== null && isValid(parseDate(`${match[1]}-${match[2]?.padStart(2, '0')}-${match[3]?.padStart(2, '0')}`));
	return isCompleteDate ? undefined : i18n.t('operate.shared.validators.date');
};

const DateInput = forwardRef<HTMLDivElement, Props>(({type, ...props}, ref) => {
	return (
		<Field name={`${type}Date`} validate={validateDate}>
			{({input, meta}: {input: {value: string; onChange: (value: string) => void}; meta: {error?: string}}) => {
				return (
					<DatePickerInput
						{...props}
						size="sm"
						onChange={(event) => {
							input.onChange(event.target.value);
						}}
						ref={ref}
						placeholder="YYYY-MM-DD"
						pattern="\d{4}-\d{1,2}-\d{1,2}"
						invalid={Boolean(meta.error)}
						invalidText={meta.error}
					/>
				);
			}}
		</Field>
	);
});

export {DateInput};
