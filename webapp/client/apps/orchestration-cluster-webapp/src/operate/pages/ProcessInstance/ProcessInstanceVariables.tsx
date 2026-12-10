/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useInfiniteQuery} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import {Loading} from '@carbon/react';
import {EmptyMessage} from '#/operate/shared/EmptyMessage/EmptyMessage';
import {useProcessInstanceElementSelection} from './useProcessInstanceElementSelection';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useProcessInstanceModification} from './useProcessInstanceModification';
import {useVariableScope} from './useVariableScope';
import {hasProcessInstanceSelection} from './processInstanceSearch';
import {variablesQuery} from './variables.queries';
import {VariablesError} from './VariablesError';
import {VariablesForm} from './VariablesForm';
import {VariableHistory} from './VariableHistory';
import {VariableHistoryPanel} from './VariableHistoryPanel';
import {Content, EmptyMessageContainer} from './variables.styled';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {useVariableHistoryContext} from './useVariableHistoryContext';

const VariablesList: React.FC = () => {
	const {t} = useTranslation();
	const {processInstanceId, search} = useProcessInstancePage();
	const {isFetchingElementError} = useProcessInstanceElementSelection();
	const {isModificationModeEnabled} = useProcessInstanceModification();
	const {originSelection} = useVariableHistoryContext();
	const {scopeKey, isPlaceholder, hasNoContent, hasMultipleInstances, canQuery} = useVariableScope();
	const isHistoryOpen = ENABLE_VARIABLE_HISTORY && !isModificationModeEnabled && search.variableHistory !== undefined;
	const originMatchesHistoryVariable =
		originSelection !== null && originSelection.variableKey === search.variableHistory;
	const isOriginGlobalSelection =
		originMatchesHistoryVariable && !hasProcessInstanceSelection(originSelection.selection);
	const effectiveScopeKey = isHistoryOpen && isOriginGlobalSelection ? processInstanceId : scopeKey;
	const effectiveIsPlaceholder = isHistoryOpen && isOriginGlobalSelection ? false : isPlaceholder;
	const effectiveHasNoContent = isHistoryOpen && isOriginGlobalSelection ? false : hasNoContent;
	const effectiveHasMultipleInstances = isHistoryOpen && isOriginGlobalSelection ? false : hasMultipleInstances;
	const effectiveCanQuery = isHistoryOpen && isOriginGlobalSelection ? true : canQuery;
	const {data, error, isError, isLoading} = useInfiniteQuery(
		variablesQuery({processInstanceKey: processInstanceId, scopeKey: effectiveCanQuery ? effectiveScopeKey : null}),
	);

	const emptyMessage = (
		<EmptyMessageContainer>
			<EmptyMessage message={t('operate.processInstance.variables.empty')} />
		</EmptyMessageContainer>
	);

	if ((effectiveCanQuery && isError) || isFetchingElementError) {
		return <VariablesError error={error} />;
	}

	if (effectiveHasNoContent) {
		return emptyMessage;
	}

	if (effectiveHasMultipleInstances) {
		return (
			<EmptyMessageContainer>
				<EmptyMessage message={t('operate.processInstance.variables.multiInstance')} />
			</EmptyMessageContainer>
		);
	}

	if (effectiveIsPlaceholder || (isModificationModeEnabled && effectiveScopeKey === null)) {
		return effectiveScopeKey === null ? (
			emptyMessage
		) : (
			<Content>
				<VariablesForm
					key={`${effectiveScopeKey}-${isModificationModeEnabled}`}
					scopeKey={effectiveScopeKey}
					status="empty"
				/>
			</Content>
		);
	}

	const isPending = effectiveScopeKey === null || isLoading || data === undefined;

	return (
		<Content>
			{isPending && <Loading data-testid="variables-spinner" />}
			{effectiveScopeKey !== null && (
				<VariablesForm
					key={`${effectiveScopeKey}-${isModificationModeEnabled}`}
					scopeKey={effectiveScopeKey}
					status={isPending ? 'loading' : data.pages[0]?.items.length === 0 ? 'empty' : 'variables'}
				/>
			)}
		</Content>
	);
};

const ProcessInstanceVariables: React.FC = () => (
	<VariableHistoryPanel history={VariableHistory}>
		<VariablesList />
	</VariableHistoryPanel>
);

export {ProcessInstanceVariables};
