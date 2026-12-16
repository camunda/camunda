/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {Text} from '@camunda/design-system';

type Props = {
	label: string;
	children?: React.ReactNode;
};

const VariableHistoryColumnHeader: React.FC<Props> = ({label, children}) => {
	const labelId = useId();

	return (
		<div role="group" aria-labelledby={labelId} className="flex min-h-8 min-w-0 items-center justify-between gap-2">
			<Text as="span" variant="label-sm" id={labelId} className="text-neutral-foreground-subtle">
				{label}
			</Text>
			{children}
		</div>
	);
};

export {VariableHistoryColumnHeader};
