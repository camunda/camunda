/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {
	Button,
	Dialog,
	DialogBody,
	DialogContent,
	DialogFooter,
	DialogHeader,
	DialogTitle,
} from '@camunda/design-system';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';
import {beautifyJSONPreservingNumbers} from '../beautifyJSONPreservingNumbers';
import {getSingleValueLabels} from '../getSingleValueLabels';
import type {VariableHistoryPreviousValue} from '../VariableHistoryPreviousValue';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';
import {VariableHistorySingleValue} from './VariableHistorySingleValue';

type Props = {
	title: string;
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({
	title,
	previousValue,
	newValue,
	previousValueLabel,
	onClose,
}) => {
	const {t} = useTranslation();
	const newValueLabel = t('operate.processInstance.variableHistory.newValue');

	return (
		<Dialog
			open
			onOpenChange={(open) => {
				if (!open) {
					onClose();
				}
			}}
		>
			<DialogContent size="lg">
				<DialogHeader>
					<DialogTitle>{title}</DialogTitle>
				</DialogHeader>
				<DialogBody className="flex flex-col gap-1">
					{previousValue.kind === 'value' ? (
						<>
							<div className="grid grid-cols-2 gap-4">
								<VariableHistoryColumnHeader label={previousValueLabel} />
								<VariableHistoryColumnHeader label={newValueLabel} />
							</div>
							<DiffEditor
								originalValue={beautifyJSONPreservingNumbers(previousValue.value)}
								modifiedValue={beautifyJSONPreservingNumbers(newValue)}
								originalAriaLabel={previousValueLabel}
								modifiedAriaLabel={newValueLabel}
								height="60vh"
								isInlineViewAllowed={false}
								focusesChanges
							/>
						</>
					) : (
						<VariableHistorySingleValue
							label={getSingleValueLabels(t, previousValue).label}
							note={getSingleValueLabels(t, previousValue).note}
							value={beautifyJSONPreservingNumbers(newValue)}
							height="60vh"
						/>
					)}
				</DialogBody>
				<DialogFooter>
					<Button variant="secondary" onClick={onClose}>
						{t('operate.processInstance.variableHistory.close')}
					</Button>
				</DialogFooter>
			</DialogContent>
		</Dialog>
	);
};

export {VariableHistoryFullDiffModal};
