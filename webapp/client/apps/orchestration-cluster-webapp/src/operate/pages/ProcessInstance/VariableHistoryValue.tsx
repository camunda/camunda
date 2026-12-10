/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useQuery} from '@tanstack/react-query';
import {useTranslation} from 'react-i18next';
import type {VariableHistoryItem} from '@camunda/camunda-api-zod-schemas/8.11';
import {ForbiddenError} from '#/shared/errors';
import {variableHistoryItemQuery} from './variableHistory.queries';

type Props = {
	item: VariableHistoryItem;
	errorAlert: React.ComponentType<{title: string; onRetry?: () => void}>;
};

function VariableHistoryValue({item, errorAlert: ErrorAlert}: Props) {
	const {t} = useTranslation();
	const query = useQuery(variableHistoryItemQuery(item));
	if (item.isTruncated && query.isError) {
		const isForbidden = query.error instanceof ForbiddenError;
		return (
			<ErrorAlert
				title={t(
					isForbidden
						? 'operate.processInstance.variableHistory.fullValueForbidden'
						: 'operate.processInstance.variableHistory.fullValueError',
				)}
				onRetry={isForbidden ? undefined : () => void query.refetch()}
			/>
		);
	}
	const value = item.isTruncated ? query.data?.value : item.value;
	if (value === undefined) {
		return <span role="status">{t('operate.processInstance.variables.loadingValue')}</span>;
	}
	return (
		<pre style={{whiteSpace: 'pre-wrap', overflowWrap: 'anywhere'}}>
			<code>{value}</code>
		</pre>
	);
}

export {VariableHistoryValue};
