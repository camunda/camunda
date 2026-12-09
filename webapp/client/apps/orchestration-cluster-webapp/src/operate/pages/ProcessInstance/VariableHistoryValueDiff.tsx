/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {useTranslation} from 'react-i18next';
import {beautifyJSON} from '#/shared/json/beautifyJSON';
import {CopyButton} from '#/operate/shared/CopyButton/CopyButton';
import {DiffEditor} from '#/operate/shared/Editors/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/RichTextEditor';
import {getDiffEditorHeight} from './getDiffEditorHeight';
import {getPreviousValueLabel} from './getPreviousValueLabel';
import {isValueUnavailable} from './isValueUnavailable';
import type {PreviousValue} from './useVariableHistoryEntry';
import {DiffColumnHeader, DiffColumns, DiffContainer, Placeholder} from './variableHistory.styled';

type Props = {
	previousValue: PreviousValue;
	newValue: string | undefined;
};

const ColumnHeader: React.FC<{label: string; rawValue: string | null; placeholder: string}> = ({
	label,
	rawValue,
	placeholder,
}) => {
	const labelId = useId();

	return (
		<DiffColumnHeader role="group" aria-labelledby={labelId}>
			<span id={labelId}>{label}</span>
			{rawValue === null ? (
				<Placeholder>{placeholder}</Placeholder>
			) : (
				<CopyButton value={rawValue} hasIconOnly tooltipAlignment="end" />
			)}
		</DiffColumnHeader>
	);
};

const VariableHistoryValueDiff: React.FC<Props> = ({previousValue, newValue}) => {
	const {t} = useTranslation();
	const previousRaw =
		previousValue.kind === 'value' && !isValueUnavailable(previousValue.value) ? previousValue.value : null;
	const newRaw = isValueUnavailable(newValue) ? null : newValue;
	const previousText = previousRaw === null ? '' : beautifyJSON(previousRaw);
	const newText = newRaw === null ? '' : beautifyJSON(newRaw);

	return (
		<DiffContainer>
			<DiffColumns>
				<ColumnHeader
					label={t('operate.processInstance.variableHistory.previousValue')}
					rawValue={previousRaw}
					placeholder={getPreviousValueLabel(t, previousValue)}
				/>
				<ColumnHeader
					label={t('operate.processInstance.variableHistory.newValue')}
					rawValue={newRaw}
					placeholder={t('operate.processInstance.variableHistory.valueUnavailable')}
				/>
			</DiffColumns>
			{previousValue.kind === 'value' ? (
				<DiffEditor
					originalValue={previousText}
					modifiedValue={newText}
					height={getDiffEditorHeight(previousText, newText)}
					isInlineViewAllowed={false}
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
