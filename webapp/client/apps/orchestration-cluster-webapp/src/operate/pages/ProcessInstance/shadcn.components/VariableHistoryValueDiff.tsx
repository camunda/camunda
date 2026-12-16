/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {CopyButton} from '@camunda/design-system';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';
import {beautifyJSONPreservingNumbers} from '../beautifyJSONPreservingNumbers';
import {getDiffEditorHeight} from '../getDiffEditorHeight';
import {getSingleValueLabels} from '../getSingleValueLabels';
import type {VariableHistoryPreviousValue} from '../VariableHistoryPreviousValue';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';
import {VariableHistorySingleValue} from './VariableHistorySingleValue';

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
			<div className="flex flex-col gap-1">
				<VariableHistorySingleValue
					label={label}
					note={note}
					value={newText}
					height={getDiffEditorHeight('', newText)}
					action={<CopyButton value={newValue} size="sm" copyLabel={copyLabel} />}
				/>
			</div>
		);
	}

	const newValueLabel = t('operate.processInstance.variableHistory.newValue');
	const previousText = beautifyJSONPreservingNumbers(previousValue.value);

	return (
		<div className="flex flex-col gap-1">
			<div className="grid grid-cols-2 gap-4">
				<VariableHistoryColumnHeader label={previousValueLabel}>
					<CopyButton
						value={previousValue.value}
						size="sm"
						copyLabel={t('operate.processInstance.variableHistory.copyPreviousValue')}
					/>
				</VariableHistoryColumnHeader>
				<VariableHistoryColumnHeader label={newValueLabel}>
					<CopyButton
						value={newValue}
						size="sm"
						copyLabel={t('operate.processInstance.variableHistory.copyNewValue')}
					/>
				</VariableHistoryColumnHeader>
			</div>
			<div className="overflow-hidden rounded-sm border border-border">
				<DiffEditor
					originalValue={previousText}
					modifiedValue={newText}
					originalAriaLabel={previousValueLabel}
					modifiedAriaLabel={newValueLabel}
					height={getDiffEditorHeight(previousText, newText)}
					isInlineViewAllowed={false}
					focusesChanges
				/>
			</div>
		</div>
	);
};

export {VariableHistoryValueDiff};
