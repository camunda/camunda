/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {RichTextEditor} from '#/operate/shared/Editors/RichTextEditor';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';
import {SingleValueNote} from './variableHistory.styled';

type Props = {
	label: string;
	note: string | null;
	value: string;
	height: string;
	action?: React.ReactNode;
};

const VariableHistorySingleValue: React.FC<Props> = ({label, note, value, height, action}) => (
	<>
		<VariableHistoryColumnHeader label={label}>{action}</VariableHistoryColumnHeader>
		{note !== null && <SingleValueNote>{note}</SingleValueNote>}
		<RichTextEditor value={value} readOnly autoFocus={false} height={height} options={{ariaLabel: label}} />
	</>
);

export {VariableHistorySingleValue};
