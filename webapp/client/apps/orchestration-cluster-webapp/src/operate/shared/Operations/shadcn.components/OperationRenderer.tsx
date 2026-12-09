/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OperationItem} from '#/operate/shared/OperationItem/shadcn.components/OperationItem';
import {useTranslation} from 'react-i18next';
import {Cancel} from './Cancel';
import {Delete} from './Delete';
import {ResolveIncident} from './ResolveIncident';
import {Resume} from './Resume';
import {Suspend} from './Suspend';
import type {OperationSlot} from '#/operate/shared/Operations/types';

type Props = {
	operation: OperationSlot;
	processInstanceKey: string;
};

const OperationRenderer: React.FC<Props> = ({operation, processInstanceKey}) => {
	const {t} = useTranslation();

	if (operation === null) {
		return <li aria-hidden className="size-8 shrink-0" />;
	}

	const baseProps = {
		processInstanceKey,
		onExecute: operation.onExecute,
		disabled: operation.disabled,
	};

	switch (operation.type) {
		case 'RESOLVE_INCIDENT':
			return <ResolveIncident {...baseProps} />;
		case 'CANCEL_PROCESS_INSTANCE':
			return <Cancel {...baseProps} />;
		case 'DELETE_PROCESS_INSTANCE':
			return <Delete {...baseProps} />;
		case 'SUSPEND_PROCESS_INSTANCE':
			return <Suspend {...baseProps} />;
		case 'RESUME_PROCESS_INSTANCE':
			return <Resume {...baseProps} />;
		case 'ENTER_MODIFICATION_MODE':
			return (
				<OperationItem
					type="ENTER_MODIFICATION_MODE"
					onClick={operation.onExecute}
					title={operation.label || t('operate.shared.ds.operations.modifyTitle', {processInstanceKey})}
					disabled={operation.disabled}
					size="sm"
				/>
			);
		default:
			return null;
	}
};

export {OperationRenderer};
