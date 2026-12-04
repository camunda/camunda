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
import {beautifyJSON} from '#/shared/json/beautifyJSON';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';

type Props = {
	variableName: string;
	previousValue: string;
	newValue: string;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({variableName, previousValue, newValue, onClose}) => {
	const {t} = useTranslation();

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
					<DialogTitle>{t('operate.processInstance.variableHistory.fullDiffTitle', {name: variableName})}</DialogTitle>
				</DialogHeader>
				<DialogBody>
					<DiffEditor
						originalValue={beautifyJSON(previousValue)}
						modifiedValue={beautifyJSON(newValue)}
						height="60vh"
						isInlineViewAllowed={false}
					/>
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
