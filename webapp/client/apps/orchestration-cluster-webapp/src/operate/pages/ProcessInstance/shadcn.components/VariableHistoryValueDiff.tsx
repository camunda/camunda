/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {useTranslation} from 'react-i18next';
import {Text} from '@camunda/design-system';
import {beautifyJSON} from '#/shared/json/beautifyJSON';
import {CopyButton} from '#/operate/shared/CopyButton/shadcn.components/CopyButton';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/shadcn.components/RichTextEditor';
import {getDiffEditorHeight} from '../getDiffEditorHeight';
import {getPreviousValueLabel} from '../getPreviousValueLabel';
import {isValueUnavailable} from '../isValueUnavailable';
import type {PreviousValue} from '../useVariableHistoryEntry';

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
		<div role="group" aria-labelledby={labelId} className="flex min-h-8 min-w-0 items-center justify-between gap-2">
			<Text as="span" variant="label-sm" id={labelId} className="text-neutral-foreground-subtle">
				{label}
			</Text>
			{rawValue === null ? (
				<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle italic">
					{placeholder}
				</Text>
			) : (
				<CopyButton value={rawValue} hasIconOnly tooltipAlignment="end" />
			)}
		</div>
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
		<div className="flex flex-col gap-1">
			<div className="grid grid-cols-2 gap-4">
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
			</div>
			{previousValue.kind === 'value' ? (
				<div className="overflow-hidden rounded-sm border border-border">
					<DiffEditor
						originalValue={previousText}
						modifiedValue={newText}
						height={getDiffEditorHeight(previousText, newText)}
						isInlineViewAllowed={false}
					/>
				</div>
			) : (
				<div className="grid grid-cols-2 gap-4">
					<div />
					<div className="overflow-hidden rounded-sm border border-border">
						<RichTextEditor value={newText} readOnly autoFocus={false} height={getDiffEditorHeight('', newText)} />
					</div>
				</div>
			)}
		</div>
	);
};

export {VariableHistoryValueDiff};
