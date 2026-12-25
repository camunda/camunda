/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createPortal} from 'react-dom';
import {Modal} from '@carbon/react';
import {FullDiffContent} from './variableHistory.styled';

type Props = {
	title: string;
	children: React.ReactNode;
	isOpen: boolean;
	launcherButtonRef: React.RefObject<HTMLButtonElement | null>;
	onClose: () => void;
};

const VariableHistoryFullDiffModal: React.FC<Props> = ({title, children, isOpen, launcherButtonRef, onClose}) => {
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
				{children}
			</FullDiffContent>
		</Modal>,
		document.querySelector('main') ?? document.body,
	);
};

export {VariableHistoryFullDiffModal};
