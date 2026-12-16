/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {useTranslation} from 'react-i18next';
import {CopyButton, Text} from '@camunda/design-system';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/shadcn.components/RichTextEditor';
import {beautifyJSONPreservingNumbers} from '../beautifyJSONPreservingNumbers';
import {getDiffEditorHeight} from '../getDiffEditorHeight';
import {getPreviousValueLabel} from '../getPreviousValueLabel';
import type {VariableHistoryPreviousValue} from '../VariableHistoryPreviousValue';

type Props = {
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
};

const ColumnHeader: React.FC<{label: string; children: React.ReactNode}> = ({label, children}) => {
	const labelId = useId();

	return (
		<div role="group" aria-labelledby={labelId} className="flex min-h-8 min-w-0 items-center justify-between gap-2">
			<Text as="span" variant="label-sm" id={labelId} className="text-neutral-foreground-subtle">
				{label}
			</Text>
			{children}
		</div>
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
			<div className="flex flex-col gap-1">
				<ColumnHeader label={initialValueLabel}>
					<CopyButton
						value={newValue}
						size="sm"
						copyLabel={t('operate.processInstance.variableHistory.copyInitialValue')}
					/>
				</ColumnHeader>
				<div className="overflow-hidden rounded-sm border border-border">
					<RichTextEditor
						value={newText}
						readOnly
						autoFocus={false}
						height={getDiffEditorHeight('', newText)}
						options={{ariaLabel: initialValueLabel}}
					/>
				</div>
			</div>
		);
	}

	return (
		<div className="flex flex-col gap-1">
			<div className="grid grid-cols-2 gap-4">
				<ColumnHeader label={previousValueLabel}>
					{previousValue.kind === 'value' ? (
						<CopyButton
							value={previousValue.value}
							size="sm"
							copyLabel={t('operate.processInstance.variableHistory.copyPreviousValue')}
						/>
					) : (
						<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle italic">
							{getPreviousValueLabel(t, previousValue)}
						</Text>
					)}
				</ColumnHeader>
				<ColumnHeader label={newValueLabel}>
					<CopyButton
						value={newValue}
						size="sm"
						copyLabel={t('operate.processInstance.variableHistory.copyNewValue')}
					/>
				</ColumnHeader>
			</div>
			{previousValue.kind === 'value' ? (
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
