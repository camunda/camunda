/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useId} from 'react';
import {DiffColumnHeader} from './variableHistory.styled';

type Props = {
	label: string;
	children?: React.ReactNode;
};

const VariableHistoryColumnHeader: React.FC<Props> = ({label, children}) => {
	const labelId = useId();

	return (
		<DiffColumnHeader role="group" aria-labelledby={labelId}>
			<span id={labelId}>{label}</span>
			{children}
		</DiffColumnHeader>
	);
};

export {VariableHistoryColumnHeader};
