/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useForm, useFormState} from 'react-final-form';
import {useTranslation} from 'react-i18next';
import {Button} from '@carbon/react';
import {Edit} from '@carbon/react/icons';
import type {Variable} from '@camunda/camunda-api-zod-schemas/8.11';
import {parseDocumentVariable} from './parseDocumentVariable';
import {ExistingVariableValue} from './ExistingVariableValue';
import {EditVariableModalButton} from './EditVariableModalButton';
import {VariableEditButtons} from './VariableEditButtons';
import {ViewFullVariableButton} from './ViewFullVariableButton';
import type {VariableFormValues} from './variableFormValues';
import {Operations} from './variables.styled';
import {CurrentValue, ValuePreview} from './variableHistory.styled';

const VariableHistoryCurrentValue: React.FC<{variable: Variable; canEdit: boolean; forbiddenInfo: string}> = ({
	variable,
	canEdit,
	forbiddenInfo,
}) => {
	const {name, value, variableKey, isTruncated} = variable;
	const {t} = useTranslation();
	const form = useForm<VariableFormValues>();
	const {initialValues, submitting} = useFormState<VariableFormValues>();

	if (initialValues?.name === name && canEdit) {
		return (
			<CurrentValue>
				<ExistingVariableValue
					variableKey={variableKey}
					variableName={name}
					variableValue={value}
					isTruncated={isTruncated}
				/>
				<Operations>
					<EditVariableModalButton
						variableKey={variableKey}
						variableName={name}
						variableValue={value}
						isTruncated={isTruncated}
					/>
					<VariableEditButtons />
				</Operations>
			</CurrentValue>
		);
	}

	return (
		<CurrentValue>
			<ValuePreview>{value}</ValuePreview>
			<Operations>
				<ViewFullVariableButton
					key={String(canEdit)}
					variableKey={variableKey}
					variableName={name}
					canEdit={canEdit}
					forbiddenInfo={forbiddenInfo}
				/>
				{canEdit && parseDocumentVariable(value, isTruncated) === null && (
					<Button
						kind="ghost"
						size="sm"
						tooltipPosition="top"
						iconDescription={t('operate.processInstance.variables.editDescription')}
						aria-label={t('operate.processInstance.variables.edit', {name})}
						disabled={submitting}
						onClick={() => {
							form.reset({name, value, variableKey});
							form.change('value', value);
						}}
						hasIconOnly
						renderIcon={Edit}
					/>
				)}
			</Operations>
		</CurrentValue>
	);
};

export {VariableHistoryCurrentValue};
