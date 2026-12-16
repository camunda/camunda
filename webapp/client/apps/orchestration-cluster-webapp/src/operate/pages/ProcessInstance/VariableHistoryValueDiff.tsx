/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {useTranslation} from 'react-i18next';
import {CopyButton} from '#/operate/shared/CopyButton/CopyButton';
import {DiffEditor} from '#/operate/shared/Editors/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/RichTextEditor';
import {beautifyJSONPreservingNumbers} from './beautifyJSONPreservingNumbers';
import {getDiffEditorHeight} from './getDiffEditorHeight';
import {getPreviousValueLabel} from './getPreviousValueLabel';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';
import {DiffColumnHeader, DiffColumns, DiffContainer, Placeholder} from './variableHistory.styled';

type Props = {
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
};

const ColumnHeader: React.FC<{label: string; children: React.ReactNode}> = ({label, children}) => {
	const labelId = useId();

	return (
		<DiffColumnHeader role="group" aria-labelledby={labelId}>
			<span id={labelId}>{label}</span>
			{children}
		</DiffColumnHeader>
	);
};

const VariableHistoryValueDiff: React.FC<Props> = ({previousValue, newValue, previousValueLabel}) => {
	const {t} = useTranslation();
	const newValueLabel = t('operate.processInstance.variableHistory.newValue');
	const previousText = previousValue.kind === 'value' ? beautifyJSONPreservingNumbers(previousValue.value) : '';
	const newText = beautifyJSONPreservingNumbers(newValue);

	if (previousValue.kind === 'initial') {
		const initialValueLabel = t('operate.processInstance.variableHistory.initialValue');

		return (
			<DiffContainer>
				<ColumnHeader label={initialValueLabel}>
					<CopyButton
						value={newValue}
						label={t('operate.processInstance.variableHistory.copyInitialValue')}
						hasIconOnly
						tooltipAlignment="end"
					/>
				</ColumnHeader>
				<RichTextEditor
					value={newText}
					readOnly
					autoFocus={false}
					height={getDiffEditorHeight('', newText)}
					options={{ariaLabel: initialValueLabel}}
				/>
			</DiffContainer>
		);
	}

	return (
		<DiffContainer>
			<DiffColumns>
				<ColumnHeader label={previousValueLabel}>
					{previousValue.kind === 'value' ? (
						<CopyButton
							value={previousValue.value}
							label={t('operate.processInstance.variableHistory.copyPreviousValue')}
							hasIconOnly
							tooltipAlignment="end"
						/>
					) : (
						<Placeholder>{getPreviousValueLabel(t, previousValue)}</Placeholder>
					)}
				</ColumnHeader>
				<ColumnHeader label={newValueLabel}>
					<CopyButton
						value={newValue}
						label={t('operate.processInstance.variableHistory.copyNewValue')}
						hasIconOnly
						tooltipAlignment="end"
					/>
				</ColumnHeader>
			</DiffColumns>
			{previousValue.kind === 'value' ? (
				<DiffEditor
					originalValue={previousText}
					modifiedValue={newText}
					originalAriaLabel={previousValueLabel}
					modifiedAriaLabel={newValueLabel}
					height={getDiffEditorHeight(previousText, newText)}
					isInlineViewAllowed={false}
					focusesChanges
				/>
			) : (
				<DiffColumns>
					<div />
					<RichTextEditor value={newText} readOnly autoFocus={false} height={getDiffEditorHeight('', newText)} />
				</DiffColumns>
			)}
		</DiffContainer>
	);
};

export {VariableHistoryValueDiff};
