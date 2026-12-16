/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Activity, useLayoutEffect, useRef} from 'react';
import {useTranslation} from 'react-i18next';
import {useProcessInstancePage} from './useProcessInstancePage';
import {useProcessInstanceModification} from './useProcessInstanceModification';
import {ENABLE_VARIABLE_HISTORY} from '#/shared/feature-flags';

type Props = {
	history: React.ComponentType<{variableKey: string}>;
	children: React.ReactNode;
};

function VariableHistoryPanel({history: History, children}: Props) {
	const {t} = useTranslation();
	const {processInstanceId, search} = useProcessInstancePage();
	const {isModificationModeEnabled} = useProcessInstanceModification();
	const variableKey = ENABLE_VARIABLE_HISTORY && !isModificationModeEnabled ? search.variableHistory : undefined;
	const previousKey = useRef(variableKey);
	const listRef = useRef<HTMLElement>(null);

	useLayoutEffect(() => {
		const list = listRef.current;
		if (variableKey === undefined && previousKey.current !== undefined && list !== null) {
			const trigger = list.querySelector<HTMLButtonElement>(`[data-history-key="${CSS.escape(previousKey.current)}"]`);
			(trigger ?? list).focus();
		}
		previousKey.current = variableKey;
	}, [variableKey]);

	if (!ENABLE_VARIABLE_HISTORY) {
		return children;
	}

	return (
		<>
			{variableKey !== undefined && <History key={`${processInstanceId}-${variableKey}`} variableKey={variableKey} />}
			<Activity mode={variableKey === undefined ? 'visible' : 'hidden'}>
				<section
					ref={listRef}
					tabIndex={-1}
					aria-label={t('operate.processInstance.variables.list')}
					style={{height: '100%', minHeight: 0}}
				>
					{children}
				</section>
			</Activity>
		</>
	);
}

export {VariableHistoryPanel};
