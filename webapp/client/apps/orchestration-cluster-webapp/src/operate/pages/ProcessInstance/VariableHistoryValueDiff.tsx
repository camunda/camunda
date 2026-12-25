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
import {DiffColumnHeader, DiffColumns, DiffContainer} from './variableHistory.styled';

type Props = {
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
	isFullSize: boolean;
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

const VariableHistoryValueDiff: React.FC<Props> = ({previousValue, newValue, previousValueLabel, isFullSize}) => {
	const {t} = useTranslation();
	const previousText = previousValue.kind === 'value' ? beautifyJSONPreservingNumbers(previousValue.value) : '';
	const newText = beautifyJSONPreservingNumbers(newValue);
	const height = isFullSize ? '60vh' : getDiffEditorHeight(previousText, newText);
	const originalLabel = getPreviousValueLabel(t, previousValue, previousValueLabel);
	const isInitial = originalLabel === null;
	const newValueLabel = t(
		isInitial
			? 'operate.processInstance.variableHistory.initialValue'
			: 'operate.processInstance.variableHistory.newValue',
	);

	return (
		<DiffContainer>
			<DiffColumns>
				{!isInitial && (
					<ColumnHeader label={originalLabel}>
						{!isFullSize && previousValue.kind === 'value' && (
							<CopyButton
								value={previousValue.value}
								label={t('operate.processInstance.variableHistory.copyPreviousValue')}
								hasIconOnly
								tooltipAlignment="end"
							/>
						)}
					</ColumnHeader>
				)}
				<ColumnHeader label={newValueLabel}>
					{!isFullSize && (
						<CopyButton
							value={newValue}
							label={t(
								isInitial
									? 'operate.processInstance.variableHistory.copyInitialValue'
									: 'operate.processInstance.variableHistory.copyNewValue',
							)}
							hasIconOnly
							tooltipAlignment="end"
						/>
					)}
				</ColumnHeader>
			</DiffColumns>
			<div style={{height}}>
				{isInitial ? (
					<RichTextEditor
						value={newText}
						readOnly
						autoFocus={false}
						height="100%"
						options={{ariaLabel: newValueLabel}}
					/>
				) : (
					<DiffEditor
						originalValue={previousText}
						modifiedValue={newText}
						originalAriaLabel={originalLabel}
						modifiedAriaLabel={newValueLabel}
						height="100%"
						isInlineViewAllowed={false}
						focusesChanges
					/>
				)}
			</div>
		</DiffContainer>
	);
};

export {VariableHistoryValueDiff};
