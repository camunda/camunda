/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Trans, useTranslation} from 'react-i18next';
import {
	AlertDialog,
	AlertDialogAction,
	AlertDialogCancel,
	AlertDialogContent,
	AlertDialogDescription,
	AlertDialogFooter,
	AlertDialogHeader,
	AlertDialogTitle,
} from '@camunda/design-system';
import type {Intent} from '#/tasklist/modules/case-details/caseTaskMachine';

const DESCRIPTION_KEYS: Record<Intent['type'], string> = {
	edit: 'tasklist.caseTaskTakeoverEdit',
	assign: 'tasklist.caseTaskTakeoverAssign',
	saveDraft: 'tasklist.caseTaskTakeoverSaveDraft',
	complete: 'tasklist.caseTaskTakeoverComplete',
};

type Props = {
	/** What the case worker did; the dialog is closed when `null`. */
	intent: Intent['type'] | null;
	assignee: string | null;
	onConfirm: () => void;
	onCancel: () => void;
};

const CaseTaskTakeoverDialog: React.FC<Props> = ({intent, assignee, onConfirm, onCancel}) => {
	const {t} = useTranslation();

	return (
		<AlertDialog
			open={intent !== null}
			onOpenChange={(open) => {
				if (!open) {
					onCancel();
				}
			}}
		>
			<AlertDialogContent>
				<AlertDialogHeader>
					<AlertDialogTitle>{t('tasklist.caseTaskTakeoverTitle')}</AlertDialogTitle>
				</AlertDialogHeader>
				<AlertDialogDescription>
					{intent === null ? null : (
						<Trans i18nKey={DESCRIPTION_KEYS[intent]} values={{assignee}} components={{strong: <strong />}} />
					)}
				</AlertDialogDescription>
				<AlertDialogFooter>
					<AlertDialogCancel>{t('tasklist.caseTaskTakeoverCancel')}</AlertDialogCancel>
					<AlertDialogAction
						onClick={(event) => {
							event.preventDefault();
							onConfirm();
						}}
					>
						{t('tasklist.taskDetailsAssignToMe')}
					</AlertDialogAction>
				</AlertDialogFooter>
			</AlertDialogContent>
		</AlertDialog>
	);
};

export {CaseTaskTakeoverDialog};
