/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {BusinessObjects} from 'bpmn-js/lib/NavigatedViewer';
import {useProcessInstanceElementSelection} from './useProcessInstanceElementSelection';
import {useVariableHistoryStepPreview} from './useVariableHistoryStepPreview';
import {IdentifierText, StepButton} from './variableHistory.styled';

type Props = {
	elementId: string | null;
	elementInstanceKey: string | null;
	businessObjects?: BusinessObjects;
	resolveElementName: (elementId: string) => string;
};

const StepControl: React.FC<{elementId: string; elementInstanceKey: string | null; name: string}> = ({
	elementId,
	elementInstanceKey,
	name,
}) => {
	const {selectElement, selectElementInstance} = useProcessInstanceElementSelection();
	const previewHandlers = useVariableHistoryStepPreview(elementId);

	return (
		<StepButton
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
		</StepButton>
	);
};

const VariableHistoryStep: React.FC<Props> = ({elementId, elementInstanceKey, businessObjects, resolveElementName}) => {
	if (elementId === null) {
		return <span>—</span>;
	}

	if (businessObjects !== undefined && businessObjects[elementId] === undefined) {
		return <IdentifierText title={elementId}>{elementId}</IdentifierText>;
	}

	return (
		<StepControl elementId={elementId} elementInstanceKey={elementInstanceKey} name={resolveElementName(elementId)} />
	);
};

export {VariableHistoryStep};
