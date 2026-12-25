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
	isFullSize: boolean;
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
		<div className="flex flex-col gap-1">
			<div className="grid auto-cols-fr grid-flow-col gap-4">
				{!isInitial && (
					<ColumnHeader label={originalLabel}>
						{!isFullSize && previousValue.kind === 'value' && (
							<CopyButton
								value={previousValue.value}
								size="sm"
								copyLabel={t('operate.processInstance.variableHistory.copyPreviousValue')}
							/>
						)}
					</ColumnHeader>
				)}
				<ColumnHeader label={newValueLabel}>
					{!isFullSize && (
						<CopyButton
							value={newValue}
							size="sm"
							copyLabel={t(
								isInitial
									? 'operate.processInstance.variableHistory.copyInitialValue'
									: 'operate.processInstance.variableHistory.copyNewValue',
							)}
						/>
					)}
				</ColumnHeader>
			</div>
			<div className="overflow-hidden rounded-sm border border-border" style={{height}}>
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
		</div>
	);
};

export {VariableHistoryValueDiff};
