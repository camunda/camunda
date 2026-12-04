/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useTranslation} from 'react-i18next';
import {Button} from '@carbon/react';
import {RecentlyViewed} from '@carbon/react/icons';
import {useVariableHistoryButton} from './useVariableHistoryButton';

const VariableHistoryButton: React.FC<{variableKey: string; variableName: string}> = ({variableKey, variableName}) => {
	const {t} = useTranslation();
	const {ref, onClick} = useVariableHistoryButton(variableKey);
	const label = t('operate.processInstance.variableHistory.viewHistory', {name: variableName});

	return (
		<Button
			ref={ref}
			kind="ghost"
			size="sm"
			tooltipPosition="left"
			iconDescription={label}
			aria-label={label}
			hasIconOnly
			renderIcon={RecentlyViewed}
			onClick={onClick}
		/>
	);
};

export {VariableHistoryButton};
