/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createPortal} from 'react-dom';
import {useTranslation} from 'react-i18next';
import {Modal} from '@carbon/react';
import {DiffEditor} from '#/operate/shared/Editors/DiffEditor';
import {beautifyJSONPreservingNumbers} from './beautifyJSONPreservingNumbers';
import {getSingleValueLabels} from './getSingleValueLabels';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';
import {VariableHistorySingleValue} from './VariableHistorySingleValue';
import {DiffColumns, FullDiffContent} from './variableHistory.styled';

type Props = {
	title: string;
	previousValue: VariableHistoryPreviousValue;
	newValue: string;
	previousValueLabel: string;
	isOpen: boolean;
	launcherButtonRef: React.RefObject<HTMLButtonElement | null>;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({
	title,
	previousValue,
	newValue,
	previousValueLabel,
	isOpen,
	launcherButtonRef,
	onClose,
}) => {
	const {t} = useTranslation();
	const newValueLabel = t('operate.processInstance.variableHistory.newValue');

	return createPortal(
		<Modal
			open={isOpen}
			passiveModal
			size="lg"
			modalHeading={title}
			launcherButtonRef={launcherButtonRef}
			onRequestClose={onClose}
		>
			<FullDiffContent data-modal-primary-focus tabIndex={-1}>
				{previousValue.kind === 'value' ? (
					<>
						<DiffColumns>
							<VariableHistoryColumnHeader label={previousValueLabel} />
							<VariableHistoryColumnHeader label={newValueLabel} />
						</DiffColumns>
						{isOpen && (
							<DiffEditor
								originalValue={beautifyJSONPreservingNumbers(previousValue.value)}
								modifiedValue={beautifyJSONPreservingNumbers(newValue)}
								originalAriaLabel={previousValueLabel}
								modifiedAriaLabel={newValueLabel}
								height="60vh"
								isInlineViewAllowed={false}
								focusesChanges
							/>
						)}
					</>
				) : (
					isOpen && (
						<VariableHistorySingleValue
							label={getSingleValueLabels(t, previousValue).label}
							note={getSingleValueLabels(t, previousValue).note}
							value={beautifyJSONPreservingNumbers(newValue)}
							height="60vh"
						/>
					)
				)}
			</FullDiffContent>
		</Modal>,
		document.querySelector('main') ?? document.body,
	);
};

export {VariableHistoryFullDiffModal};
