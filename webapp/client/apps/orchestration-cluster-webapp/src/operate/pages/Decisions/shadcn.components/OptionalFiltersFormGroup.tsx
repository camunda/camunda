/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useMemo} from 'react';
import {useTranslation} from 'react-i18next';
import {Heading} from '@camunda/design-system';
import {
	OptionalFiltersFormGroup as SharedOptionalFiltersFormGroup,
	type OptionalFilterDefinition,
} from '#/operate/shared/OptionalFiltersFormGroup/shadcn.components/OptionalFiltersFormGroup';
import {DateTimeRangePickerField} from '#/operate/shared/DateTimeRangePickerField/shadcn.components/DateTimeRangePickerField';
import {mergeValidators} from '#/operate/shared/utils/mergeValidators';
import {
	validateDecisionIdsCharacters,
	validateDecisionIdsLength,
	validatesDecisionIdsComplete,
	validateParentInstanceIdCharacters,
	validateParentInstanceIdComplete,
	validateParentInstanceIdNotTooLong,
} from '#/operate/shared/utils/validators';
import type {OptionalFilter, OptionalFilterValues} from '../optionalFilters';

type Props = {
	filters: OptionalFilterValues;
	visibleFilters: OptionalFilter[];
	onVisibleFilterChange: React.Dispatch<React.SetStateAction<OptionalFilter[]>>;
	onFilterClear?: (keys: string[]) => void;
};

const OptionalFiltersFormGroup: React.FC<Props> = ({filters, visibleFilters, onVisibleFilterChange, onFilterClear}) => {
	const {t} = useTranslation();

	const definitions = useMemo<OptionalFilterDefinition<OptionalFilter>[]>(
		() => [
			{
				id: 'decisionEvaluationInstanceKey',
				keys: ['decisionEvaluationInstanceKey'],
				label: t('operate.decisions.ds.filters.decisionInstanceKey'),
				type: 'multiline',
				placeholder: t('operate.decisions.filters.decisionInstanceKeyPlaceholder'),
				rows: 1,
				validate: mergeValidators(
					validateDecisionIdsCharacters,
					validateDecisionIdsLength,
					validatesDecisionIdsComplete,
				),
			},
			{
				id: 'processInstanceKey',
				keys: ['processInstanceKey'],
				label: t('operate.decisions.ds.filters.processInstanceKey'),
				type: 'text',
				validate: mergeValidators(
					validateParentInstanceIdComplete,
					validateParentInstanceIdNotTooLong,
					validateParentInstanceIdCharacters,
				),
			},
			{
				id: 'businessId',
				keys: ['businessId'],
				label: t('operate.decisions.filters.businessId'),
				type: 'advancedString',
				selectableOperators: ['$eq', '$like', '$in'],
			},
			{
				id: 'evaluationDateRange',
				keys: ['evaluationDateFrom', 'evaluationDateTo'],
				label: t('operate.decisions.ds.filters.evaluationDateRange'),
				type: 'custom',
				render: (removeButton) => (
					<div
						role="group"
						aria-labelledby="optional-filter-evaluationDateRange-label"
						className="flex flex-col gap-1.5"
					>
						<div className="flex items-center justify-between">
							<Heading as="h3" variant="heading-xs" id="optional-filter-evaluationDateRange-label">
								{t('operate.decisions.ds.filters.evaluationDateRange')}
							</Heading>
							{removeButton}
						</div>
						<DateTimeRangePickerField
							id="optional-filter-evaluationDateRange"
							label={t('operate.decisions.ds.filters.evaluationDateRange')}
							fromKey="evaluationDateFrom"
							toKey="evaluationDateTo"
						/>
					</div>
				),
			},
		],
		[t],
	);

	const activeFilters = useMemo<OptionalFilter[]>(
		() => [
			...(['decisionEvaluationInstanceKey', 'processInstanceKey', 'businessId'] as const).filter(
				(filter) => filters[filter] !== undefined,
			),
			...(filters.evaluationDateFrom !== undefined || filters.evaluationDateTo !== undefined
				? (['evaluationDateRange'] as const)
				: []),
		],
		[filters],
	);

	return (
		<SharedOptionalFiltersFormGroup
			definitions={definitions}
			activeFilters={activeFilters}
			visibleFilters={visibleFilters}
			onVisibleFilterChange={onVisibleFilterChange}
			onFilterClear={onFilterClear}
			getRemoveFilterLabel={(label) => t('operate.decisions.ds.filters.removeFilter', {label})}
		/>
	);
};

export {OptionalFiltersFormGroup};
