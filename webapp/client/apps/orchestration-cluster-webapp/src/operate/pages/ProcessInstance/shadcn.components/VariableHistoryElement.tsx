/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {linkVariants} from '@camunda/design-system';
import {cn} from '#/shared/cn';
import {getNameOrId} from '#/operate/pages/Processes/getElementName';
import {useProcessInstanceElementSelection} from '../useProcessInstanceElementSelection';
import {useVariableHistoryElementPreview} from '../useVariableHistoryElementPreview';

type Props = {
	elementId: string | null;
	elementInstanceKey: string | null;
	businessObjects?: BusinessObjects;
};

const ElementControl: React.FC<{elementId: string; elementInstanceKey: string | null; name: string}> = ({
	elementId,
	elementInstanceKey,
	name,
}) => {
	const {selectElement, selectElementInstance} = useProcessInstanceElementSelection();
	const previewHandlers = useVariableHistoryElementPreview(elementId);

	return (
		<button
			type="button"
			title={elementId}
			className={cn(
				linkVariants(),
				'cursor-pointer text-left text-sm',
				name === elementId ? 'wrap-anywhere' : 'break-words',
			)}
			{...previewHandlers}
			onClick={() =>
				elementInstanceKey === null
					? selectElement(elementId)
					: void selectElementInstance({elementId, elementInstanceKey})
			}
		>
			{name}
		</button>
	);
};

const VariableHistoryElement: React.FC<Props> = ({elementId, elementInstanceKey, businessObjects}) => {
	if (elementId === null) {
		return <span className="text-sm">—</span>;
	}

	if (businessObjects?.[elementId] === undefined) {
		return (
			<span className="text-sm wrap-anywhere" title={elementId}>
				{elementId}
			</span>
		);
	}

	return (
		<ElementControl
			elementId={elementId}
			elementInstanceKey={elementInstanceKey}
			name={getNameOrId(businessObjects[elementId].name, elementId)}
		/>
	);
};

export {VariableHistoryElement};
