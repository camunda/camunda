/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Text} from '@camunda/design-system';
import {RichTextEditor} from '#/operate/shared/Editors/shadcn.components/RichTextEditor';
import {VariableHistoryColumnHeader} from './VariableHistoryColumnHeader';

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
		{note !== null && (
			<Text as="p" variant="label-sm" className="m-0 text-neutral-foreground-subtle italic">
				{note}
			</Text>
		)}
		<div className="overflow-hidden rounded-sm border border-border">
			<RichTextEditor value={value} readOnly autoFocus={false} height={height} options={{ariaLabel: label}} />
		</div>
	</>
);

export {VariableHistorySingleValue};
