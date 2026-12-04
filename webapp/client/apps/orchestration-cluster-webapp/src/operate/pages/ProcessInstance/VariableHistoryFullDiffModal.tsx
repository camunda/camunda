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
import {beautifyJSON} from '#/shared/json/beautifyJSON';
import {DiffEditor} from '#/operate/shared/Editors/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/RichTextEditor';
import {getPreviousValueLabel} from './getPreviousValueLabel';
import type {PreviousValue} from './useVariableHistoryEntry';
import {DiffColumnHeader, DiffColumns, FullDiffContent, Placeholder} from './variableHistory.styled';

type Props = {
	variableName: string;
	previousValue: PreviousValue;
	newValue: string;
	isOpen: boolean;
	launcherButtonRef: React.RefObject<HTMLButtonElement | null>;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({
	variableName,
	previousValue,
	newValue,
	isOpen,
	launcherButtonRef,
	onClose,
}) => {
	const {t} = useTranslation();

	return createPortal(
		<Modal
			open={isOpen}
			passiveModal
			size="lg"
			modalHeading={t('operate.processInstance.variableHistory.fullDiffTitle', {name: variableName})}
			launcherButtonRef={launcherButtonRef}
			onRequestClose={onClose}
		>
			<FullDiffContent data-modal-primary-focus tabIndex={-1}>
				{isOpen &&
					(previousValue.kind === 'value' ? (
						<DiffEditor
							originalValue={beautifyJSON(previousValue.value)}
							modifiedValue={beautifyJSON(newValue)}
							height="60vh"
							isInlineViewAllowed={false}
						/>
					) : (
						<DiffColumns>
							<div>
								<DiffColumnHeader>
									<span>{t('operate.processInstance.variableHistory.previousValue')}</span>
									<Placeholder>{getPreviousValueLabel(t, previousValue)}</Placeholder>
								</DiffColumnHeader>
							</div>
							<RichTextEditor value={beautifyJSON(newValue)} readOnly autoFocus={false} height="60vh" />
						</DiffColumns>
					))}
			</FullDiffContent>
		</Modal>,
		document.querySelector('main') ?? document.body,
	);
};

export {VariableHistoryFullDiffModal};
