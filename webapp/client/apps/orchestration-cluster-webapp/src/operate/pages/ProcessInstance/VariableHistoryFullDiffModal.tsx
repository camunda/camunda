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

type Props = {
	variableName: string;
	previousValue: string;
	newValue: string;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({variableName, previousValue, newValue, onClose}) => {
	const {t} = useTranslation();

	return createPortal(
		<Modal
			open
			passiveModal
			size="lg"
			modalHeading={t('operate.processInstance.variableHistory.fullDiffTitle', {name: variableName})}
			onRequestClose={onClose}
		>
			<DiffEditor originalValue={beautifyJSON(previousValue)} modifiedValue={beautifyJSON(newValue)} height="60vh" />
		</Modal>,
		document.querySelector('main') ?? document.body,
	);
};

export {VariableHistoryFullDiffModal};
