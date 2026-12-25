/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {OperationItems} from '#/operate/shared/OperationItems/shadcn.components/OperationItems';
import {Spinner} from '@camunda/design-system';
import {useTranslation} from 'react-i18next';
import {OperationRenderer} from './OperationRenderer';
import type {OperationSlot} from '#/operate/shared/Operations/types';

type Props = {
	operations: OperationSlot[];
	processInstanceKey: string;
	isLoading?: boolean;
	loadingMessage?: string;
};

const Operations: React.FC<Props> = ({operations, processInstanceKey, isLoading = false, loadingMessage}) => {
	const {t} = useTranslation();

	return (
		<div className="flex flex-row items-center gap-2">
			<div className="flex size-4 items-center justify-center">
				{isLoading ? (
					<Spinner
						accessibleLabel={loadingMessage || t('operate.shared.operations.loadingMessage', {processInstanceKey})}
					/>
				) : null}
			</div>
			<OperationItems>
				{operations.map((operation, index) => (
					<OperationRenderer
						key={operation?.type ?? `empty-${index}`}
						operation={operation}
						processInstanceKey={processInstanceKey}
					/>
				))}
			</OperationItems>
		</div>
	);
};

export {Operations};
