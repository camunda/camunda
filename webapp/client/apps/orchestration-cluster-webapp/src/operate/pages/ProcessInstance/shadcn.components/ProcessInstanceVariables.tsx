/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useInfiniteQuery} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import {EmptyState, Spinner} from '@camunda/design-system';
import {Braces} from '@camunda/design-system/icons';
import {useProcessInstanceElementSelection} from '../useProcessInstanceElementSelection';
import {useProcessInstancePage} from '../useProcessInstancePage';
import {useProcessInstanceModification} from '../useProcessInstanceModification';
import {useVariableScope} from '../useVariableScope';
import {hasProcessInstanceSelection} from '../processInstanceSearch';
import {variablesQuery} from '../variables.queries';
import {VariablesError} from './VariablesError';
import {VariablesForm} from './VariablesForm';
import {VariableHistory} from './VariableHistory';
import {VariableHistoryPanel} from '../VariableHistoryPanel';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';
import {useVariableHistoryContext} from '../useVariableHistoryContext';

const CenteredMessage: React.FC<{heading: string; description: string}> = ({heading, description}) => (
	<div className="flex h-full items-center justify-center">
		<EmptyState size="sm" headingLevel={3} icon={<Braces aria-hidden />} heading={heading} description={description} />
	</div>
);

const VariablesList: React.FC = () => {
	const {t} = useTranslation();
	const {processInstanceId, search} = useProcessInstancePage();
	const {isFetchingElementError, refetchElement} = useProcessInstanceElementSelection();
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
	const {data, error, isError, isLoading, refetch} = useInfiniteQuery(
		variablesQuery({processInstanceKey: processInstanceId, scopeKey: effectiveCanQuery ? effectiveScopeKey : null}),
	);

	if ((effectiveCanQuery && isError) || isFetchingElementError) {
		return (
			<VariablesError error={error} onRetry={() => void (isFetchingElementError ? refetchElement() : refetch())} />
		);
	}

	if (effectiveHasNoContent) {
		return (
			<CenteredMessage
				heading={t('operate.processInstance.ds.variables.emptyHeading')}
				description={t('operate.processInstance.ds.variables.emptyDescription')}
			/>
		);
	}

	if (effectiveHasMultipleInstances) {
		return (
			<CenteredMessage
				heading={t('operate.processInstance.ds.operationsLog.multiInstanceHeading')}
				description={t('operate.processInstance.ds.variables.multiInstanceDescription')}
			/>
		);
	}

	if (effectiveIsPlaceholder || (isModificationModeEnabled && effectiveScopeKey === null)) {
		return effectiveScopeKey === null ? (
			<CenteredMessage
				heading={t('operate.processInstance.ds.variables.emptyHeading')}
				description={t('operate.processInstance.ds.variables.emptyDescription')}
			/>
		) : (
			<div className="relative flex h-full flex-col">
				<VariablesForm
					key={`${effectiveScopeKey}-${isModificationModeEnabled}`}
					scopeKey={effectiveScopeKey}
					status="empty"
				/>
			</div>
		);
	}

	const isPending = effectiveScopeKey === null || isLoading || data === undefined;

	return (
		<div className="relative flex h-full flex-col">
			{isPending && (
				<div className="absolute inset-0 z-10 flex items-center justify-center bg-background/60">
					<Spinner />
				</div>
			)}
			{effectiveScopeKey !== null && (
				<VariablesForm
					key={`${effectiveScopeKey}-${isModificationModeEnabled}`}
					scopeKey={effectiveScopeKey}
					status={isPending ? 'loading' : data.pages[0]?.items.length === 0 ? 'empty' : 'variables'}
				/>
			)}
		</div>
	);
};

const ProcessInstanceVariables: React.FC = () => (
	<VariableHistoryPanel history={VariableHistory}>
		<VariablesList />
	</VariableHistoryPanel>
);

export {ProcessInstanceVariables};
