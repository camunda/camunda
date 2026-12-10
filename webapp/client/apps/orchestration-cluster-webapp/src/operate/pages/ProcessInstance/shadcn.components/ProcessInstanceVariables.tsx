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
import {variablesQuery} from '../variables.queries';
import {VariablesError} from './VariablesError';
import {VariablesForm} from './VariablesForm';
import {VariableHistory} from './VariableHistory';
import {VariableHistoryPanel} from '../VariableHistoryPanel';
import {useVariableListScope} from '../useVariableListScope';

const CenteredMessage: React.FC<{heading: string; description: string}> = ({heading, description}) => (
	<div className="flex h-full items-center justify-center">
		<EmptyState size="sm" headingLevel={3} icon={<Braces aria-hidden />} heading={heading} description={description} />
	</div>
);

const VariablesList: React.FC = () => {
	const {t} = useTranslation();
	const {processInstanceId} = useProcessInstancePage();
	const {isFetchingElementError, refetchElement} = useProcessInstanceElementSelection();
	const {isModificationModeEnabled} = useProcessInstanceModification();
	const {scopeKey, isPlaceholder, hasNoContent, hasMultipleInstances, canQuery, ignoreElementSelectionError} =
		useVariableListScope();
	const {data, error, isError, isLoading, refetch} = useInfiniteQuery(
		variablesQuery({processInstanceKey: processInstanceId, scopeKey: canQuery ? scopeKey : null}),
	);

	if ((canQuery && isError) || (isFetchingElementError && !ignoreElementSelectionError)) {
		return (
			<VariablesError error={error} onRetry={() => void (isFetchingElementError ? refetchElement() : refetch())} />
		);
	}

	if (hasNoContent) {
		return (
			<CenteredMessage
				heading={t('operate.processInstance.ds.variables.emptyHeading')}
				description={t('operate.processInstance.ds.variables.emptyDescription')}
			/>
		);
	}

	if (hasMultipleInstances) {
		return (
			<CenteredMessage
				heading={t('operate.processInstance.ds.operationsLog.multiInstanceHeading')}
				description={t('operate.processInstance.ds.variables.multiInstanceDescription')}
			/>
		);
	}

	if (isPlaceholder || (isModificationModeEnabled && scopeKey === null)) {
		return scopeKey === null ? (
			<CenteredMessage
				heading={t('operate.processInstance.ds.variables.emptyHeading')}
				description={t('operate.processInstance.ds.variables.emptyDescription')}
			/>
		) : (
			<div className="relative flex h-full flex-col">
				<VariablesForm key={`${scopeKey}-${isModificationModeEnabled}`} scopeKey={scopeKey} status="empty" />
			</div>
		);
	}

	const isPending = isLoading || data === undefined;

	return (
		<div className="relative flex h-full flex-col">
			{isPending && (
				<div className="absolute inset-0 z-10 flex items-center justify-center bg-background/60">
					<Spinner />
				</div>
			)}
			{scopeKey !== null && (
				<VariablesForm
					key={`${scopeKey}-${isModificationModeEnabled}`}
					scopeKey={scopeKey}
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
