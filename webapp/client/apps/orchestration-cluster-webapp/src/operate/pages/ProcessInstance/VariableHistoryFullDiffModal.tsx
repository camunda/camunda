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
import {RichTextEditor} from '#/operate/shared/Editors/RichTextEditor';
import {beautifyJSONPreservingNumbers} from './beautifyJSONPreservingNumbers';
import {getPreviousValueLabel} from './getPreviousValueLabel';
import type {VariableHistoryPreviousValue} from './VariableHistoryPreviousValue';
import {DiffColumnHeader, DiffColumns, FullDiffContent, Placeholder} from './variableHistory.styled';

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
	const initialValueLabel = t('operate.processInstance.variableHistory.initialValue');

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
				{previousValue.kind === 'initial' ? (
					<>
						<DiffColumnHeader>
							<span>{initialValueLabel}</span>
						</DiffColumnHeader>
						{isOpen && (
							<RichTextEditor
								value={beautifyJSONPreservingNumbers(newValue)}
								readOnly
								autoFocus={false}
								height="60vh"
								options={{ariaLabel: initialValueLabel}}
							/>
						)}
					</>
				) : (
					<>
						<DiffColumns>
							<DiffColumnHeader>
								<span>{previousValueLabel}</span>
								{previousValue.kind === 'notRecorded' && (
									<Placeholder>{getPreviousValueLabel(t, previousValue)}</Placeholder>
								)}
							</DiffColumnHeader>
							<DiffColumnHeader>
								<span>{newValueLabel}</span>
							</DiffColumnHeader>
						</DiffColumns>
						{isOpen &&
							(previousValue.kind === 'value' ? (
								<DiffEditor
									originalValue={beautifyJSONPreservingNumbers(previousValue.value)}
									modifiedValue={beautifyJSONPreservingNumbers(newValue)}
									originalAriaLabel={previousValueLabel}
									modifiedAriaLabel={newValueLabel}
									height="60vh"
									isInlineViewAllowed={false}
									focusesChanges
								/>
							) : (
								<DiffColumns>
									<div />
									<RichTextEditor
										value={beautifyJSONPreservingNumbers(newValue)}
										readOnly
										autoFocus={false}
										height="60vh"
									/>
								</DiffColumns>
							))}
					</>
				)}
			</FullDiffContent>
		</Modal>,
		document.querySelector('main') ?? document.body,
	);
};

export {VariableHistoryFullDiffModal};
