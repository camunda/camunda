/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Field} from 'react-final-form';
import {useTranslation} from 'react-i18next';
import {Label, MultiSelect, type MultiSelectOption} from '@camunda/design-system';
import {cn} from '#/shared/cn';
import {spaceAndCapitalize} from '#/operate/shared/utils/spaceAndCapitalize';

type Props = {
	name: string;
	titleText: string;
	items: string[];
	// Places the label beside the select when the nearest @container is wide enough
	isInlineWhenWide?: boolean;
};

const FilterMultiSelect: React.FC<Props> = ({name, titleText, items, isInlineWhenWide}) => {
	const {t} = useTranslation();
	const labelId = `${name}-label`;

	const options: MultiSelectOption[] = items.map((item) => ({
		value: item,
		label: spaceAndCapitalize(item),
	}));

	return (
		<Field name={name}>
			{({input}) => {
				const selectedItems: string[] = Array.isArray(input.value)
					? input.value
					: typeof input.value === 'string' && input.value
						? input.value.split(',')
						: [];

				return (
					<div className={cn(isInlineWhenWide && '@[50rem]:flex @[50rem]:h-8 @[50rem]:items-center @[50rem]:gap-2')}>
						<Label id={labelId} htmlFor={name} className={cn(isInlineWhenWide && '@[50rem]:whitespace-nowrap')}>
							{titleText}
						</Label>
						<MultiSelect
							id={name}
							className={cn('mt-1.5', isInlineWhenWide && '@[50rem]:mt-0')}
							options={options}
							value={selectedItems}
							placeholder={t('operate.shared.filterMultiSelect.chooseOption')}
							searchPlaceholder={t('operate.shared.filterMultiSelect.search')}
							emptyIndicator={t('operate.shared.filterMultiSelect.noResults')}
							aria-labelledby={labelId}
							onValueChange={(value) => {
								input.onChange(value.length ? value : undefined);
							}}
							size="sm"
						/>
					</div>
				);
			}}
		</Field>
	);
};

export {FilterMultiSelect};
