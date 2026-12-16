/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {CopyButton} from '#/operate/shared/CopyButton/CopyButton';
import {DiffEditor} from '#/operate/shared/Editors/DiffEditor';
import {beautifyJSONPreservingNumbers} from './beautifyJSONPreservingNumbers';
import {getDiffEditorHeight} from './getDiffEditorHeight';
import {getSingleValueLabels} from './getSingleValueLabels';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';
import {VariableHistorySingleValue} from './VariableHistorySingleValue';
import {DiffColumns, DiffContainer} from './variableHistory.styled';

type Props = {
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
};

const VariableHistoryValueDiff: React.FC<Props> = ({previousValue, newValue, previousValueLabel}) => {
	const {t} = useTranslation();
	const newText = beautifyJSONPreservingNumbers(newValue);

	if (previousValue.kind !== 'value') {
		const {label, copyLabel, note} = getSingleValueLabels(t, previousValue);

		return (
			<DiffContainer>
				<VariableHistorySingleValue
					label={label}
					note={note}
					value={newText}
					height={getDiffEditorHeight('', newText)}
					action={<CopyButton value={newValue} label={copyLabel} hasIconOnly tooltipAlignment="end" />}
				/>
			</DiffContainer>
		);
	}

	const newValueLabel = t('operate.processInstance.variableHistory.newValue');
	const previousText = beautifyJSONPreservingNumbers(previousValue.value);

	return (
		<DiffContainer>
			<DiffColumns>
				<VariableHistoryColumnHeader label={previousValueLabel}>
					<CopyButton
						value={previousValue.value}
						label={t('operate.processInstance.variableHistory.copyPreviousValue')}
						hasIconOnly
						tooltipAlignment="end"
					/>
				</VariableHistoryColumnHeader>
				<VariableHistoryColumnHeader label={newValueLabel}>
					<CopyButton
						value={newValue}
						label={t('operate.processInstance.variableHistory.copyNewValue')}
						hasIconOnly
						tooltipAlignment="end"
					/>
				</VariableHistoryColumnHeader>
			</DiffColumns>
			<DiffEditor
				originalValue={previousText}
				modifiedValue={newText}
				originalAriaLabel={previousValueLabel}
				modifiedAriaLabel={newValueLabel}
				height={getDiffEditorHeight(previousText, newText)}
				isInlineViewAllowed={false}
				focusesChanges
			/>
		</DiffContainer>
	);
};

export {VariableHistoryValueDiff};
