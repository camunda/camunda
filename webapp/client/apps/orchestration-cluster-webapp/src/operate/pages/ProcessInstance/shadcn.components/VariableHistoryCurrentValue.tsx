/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useForm, useFormState} from 'react-final-form';
import {useTranslation} from 'react-i18next';
import {IconButton} from '@camunda/design-system';
import {Pencil} from '@camunda/design-system/icons';
import type {Variable} from '@camunda/camunda-api-zod-schemas/8.11';
import {parseDocumentVariable} from '../parseDocumentVariable';
import type {VariableFormValues} from '../variableFormValues';
import {ExistingVariableValue} from './ExistingVariableValue';
import {EditVariableModalButton} from './EditVariableModalButton';
import {VariableEditButtons} from './VariableEditButtons';
import {ViewFullVariableButton} from './ViewFullVariableButton';

const CURRENT_VALUE_CLASS = 'grid grid-cols-[minmax(0,1fr)_auto] items-center gap-x-2';
const OPERATIONS_CLASS = 'flex min-w-10 justify-end';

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
			<div className={CURRENT_VALUE_CLASS}>
				<ExistingVariableValue
					variableKey={variableKey}
					variableName={name}
					variableValue={value}
					isTruncated={isTruncated}
				/>
				<div className={OPERATIONS_CLASS}>
					<EditVariableModalButton
						variableKey={variableKey}
						variableName={name}
						variableValue={value}
						isTruncated={isTruncated}
					/>
					<VariableEditButtons />
				</div>
			</div>
		);
	}

	return (
		<div className={CURRENT_VALUE_CLASS}>
			<span className="block truncate font-mono text-xs leading-5">{value}</span>
			<div className={OPERATIONS_CLASS}>
				<ViewFullVariableButton
					key={String(canEdit)}
					variableKey={variableKey}
					variableName={name}
					canEdit={canEdit}
					forbiddenInfo={forbiddenInfo}
				/>
				{canEdit && parseDocumentVariable(value, isTruncated) === null && (
					<IconButton
						type="button"
						variant="ghost"
						size="sm"
						tooltipSide="top"
						icon={Pencil}
						label={t('operate.processInstance.variables.edit', {name})}
						disabled={submitting}
						onClick={() => {
							form.reset({name, value, variableKey});
							form.change('value', value);
						}}
					/>
				)}
			</div>
		</div>
	);
};

export {VariableHistoryCurrentValue};
