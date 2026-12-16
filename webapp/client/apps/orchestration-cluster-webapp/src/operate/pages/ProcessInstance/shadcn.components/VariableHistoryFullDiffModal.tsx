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
	Text,
} from '@camunda/design-system';
import {DiffEditor} from '#/operate/shared/Editors/shadcn.components/DiffEditor';
import {RichTextEditor} from '#/operate/shared/Editors/shadcn.components/RichTextEditor';
import {beautifyJSONPreservingNumbers} from '../beautifyJSONPreservingNumbers';
import {getPreviousValueLabel} from '../getPreviousValueLabel';
import type {VariableHistoryPreviousValue} from '../VariableHistoryPreviousValue';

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
	const initialValueLabel = t('operate.processInstance.variableHistory.initialValue');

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
					{previousValue.kind === 'initial' ? (
						<>
							<div className="flex min-h-8 items-center">
								<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
									{initialValueLabel}
								</Text>
							</div>
							<RichTextEditor
								value={beautifyJSONPreservingNumbers(newValue)}
								readOnly
								autoFocus={false}
								height="60vh"
								options={{ariaLabel: initialValueLabel}}
							/>
						</>
					) : (
						<>
							<div className="grid grid-cols-2 gap-4">
								<div className="flex min-h-8 items-center justify-between gap-2">
									<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
										{previousValueLabel}
									</Text>
									{previousValue.kind === 'notRecorded' && (
										<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle italic">
											{getPreviousValueLabel(t, previousValue)}
										</Text>
									)}
								</div>
								<div className="flex min-h-8 items-center">
									<Text as="span" variant="label-sm" className="text-neutral-foreground-subtle">
										{newValueLabel}
									</Text>
								</div>
							</div>
							{previousValue.kind === 'value' ? (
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
								<div className="grid grid-cols-2 gap-4">
									<div />
									<RichTextEditor
										value={beautifyJSONPreservingNumbers(newValue)}
										readOnly
										autoFocus={false}
										height="60vh"
									/>
								</div>
							)}
						</>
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
