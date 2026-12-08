/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId, useState} from 'react';
import {useTranslation} from 'react-i18next';
import {
	Button,
	Checkbox,
	Dialog,
	DialogBody,
	DialogContent,
	DialogDescription,
	DialogFooter,
	DialogHeader,
	DialogTitle,
	Label,
} from '@camunda/design-system';
import type {SuspensionAction} from '../ProcessOperations/useDefinitionSuspension';

const TRANSLATION_KEYS: Readonly<
	Record<SuspensionAction, {title: string; description: string; includeInstances: string; confirm: string}>
> = {
	suspend: {
		title: 'operate.processes.definitionSuspension.suspendTitle',
		description: 'operate.processes.definitionSuspension.suspendDescription',
		includeInstances: 'operate.processes.definitionSuspension.suspendInstances',
		confirm: 'operate.processes.definitionSuspension.suspend',
	},
	resume: {
		title: 'operate.processes.definitionSuspension.resumeTitle',
		description: 'operate.processes.definitionSuspension.resumeDescription',
		includeInstances: 'operate.processes.definitionSuspension.resumeInstances',
		confirm: 'operate.processes.definitionSuspension.resume',
	},
};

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
	const keys = TRANSLATION_KEYS[action];

	return (
		<Dialog
			open
			onOpenChange={(open) => {
				if (!open) {
					onClose();
				}
			}}
		>
			<DialogContent size="sm">
				<DialogHeader>
					<DialogTitle>{t(keys.title)}</DialogTitle>
				</DialogHeader>
				<DialogBody>
					<div className="space-y-6">
						<DialogDescription className="text-sm leading-5 text-foreground">
							{t(keys.description, {name, version})}
						</DialogDescription>
						<Label htmlFor={checkboxId} className="cursor-pointer items-start text-sm leading-5 font-normal">
							<Checkbox
								id={checkboxId}
								checked={includeProcessInstances}
								onCheckedChange={(checked) => setIncludeProcessInstances(checked === true)}
							/>
							{t(keys.includeInstances)}
						</Label>
					</div>
				</DialogBody>
				<DialogFooter>
					<Button type="button" variant="secondary" onClick={onClose}>
						{t('operate.processes.definitionSuspension.cancel')}
					</Button>
					<Button type="button" onClick={() => onConfirm(includeProcessInstances)}>
						{t(keys.confirm)}
					</Button>
				</DialogFooter>
			</DialogContent>
		</Dialog>
	);
};

export {SuspensionModal};
