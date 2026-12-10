/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {Checkbox, Modal, Stack} from '@carbon/react';
import type {SuspensionAction} from './useDefinitionSuspension';
import {SUSPENSION_TRANSLATION_KEYS} from './suspensionTranslationKeys';

type Props = {
	action: SuspensionAction;
	name: string;
	version: number;
	onClose: () => void;
	onConfirm: (includeProcessInstances: boolean) => void;
};

const SuspensionModal: React.FC<Props> = ({action, name, version, onClose, onConfirm}) => {
	const {t} = useTranslation();
	const checkboxId = useId();
	const [includeProcessInstances, setIncludeProcessInstances] = useState(false);
	const keys = SUSPENSION_TRANSLATION_KEYS[action];

	return (
		<Modal
			open
			modalHeading={t(keys.title)}
			primaryButtonText={t(keys.confirm)}
			secondaryButtonText={t('operate.processes.definitionSuspension.cancel')}
			onRequestSubmit={() => onConfirm(includeProcessInstances)}
			onRequestClose={onClose}
			size="sm"
		>
			<Stack gap={6}>
				<p>{t(keys.description, {name, version})}</p>
				<Checkbox
					id={checkboxId}
					labelText={t(keys.includeInstances)}
					checked={includeProcessInstances}
					onChange={(_, {checked}) => setIncludeProcessInstances(checked)}
				/>
			</Stack>
		</Modal>
	);
};

export {SuspensionModal};
