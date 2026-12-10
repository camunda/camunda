/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Button, InlineNotification} from '@carbon/react';
import {useTranslation} from 'react-i18next';
import {InlineError} from './variableHistory.styled';

function VariableHistoryError({title, onRetry}: {title: string; onRetry?: () => void}) {
	const {t} = useTranslation();
	return (
		<InlineError>
			<InlineNotification kind="error" lowContrast hideCloseButton title={title} />
			{onRetry !== undefined && (
				<Button kind="tertiary" size="sm" onClick={onRetry}>
					{t('errorGenericErrorPageButtonLabel')}
				</Button>
			)}
		</InlineError>
	);
}

export {VariableHistoryError};
