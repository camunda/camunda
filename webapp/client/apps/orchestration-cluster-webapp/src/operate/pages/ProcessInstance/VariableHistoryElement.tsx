/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {getNameOrId} from '#/operate/pages/Processes/getElementName';
import {useProcessInstanceElementSelection} from './useProcessInstanceElementSelection';
import {useVariableHistoryElementPreview} from './useVariableHistoryElementPreview';
import {ElementButton, IdentifierText} from './variableHistory.styled';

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
		<ElementButton
			type="button"
			title={elementId}
			$isIdentifier={name === elementId}
			{...previewHandlers}
			onClick={() =>
				elementInstanceKey === null
					? selectElement(elementId)
					: void selectElementInstance({elementId, elementInstanceKey})
			}
		>
			{name}
		</ElementButton>
	);
};

const VariableHistoryElement: React.FC<Props> = ({elementId, elementInstanceKey, businessObjects}) => {
	if (elementId === null) {
		return <span>—</span>;
	}

	if (businessObjects?.[elementId] === undefined) {
		return <IdentifierText title={elementId}>{elementId}</IdentifierText>;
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
