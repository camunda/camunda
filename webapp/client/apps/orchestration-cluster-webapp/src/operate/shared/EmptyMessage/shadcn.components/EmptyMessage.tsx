/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Text} from '@camunda/design-system';
import {cn} from '#/shared/cn';

type Props = {
	message: string;
	additionalInfo?: string;
	className?: string;
};

// heading-md defaults to font-semibold, but this message needs regular weight
// and is rendered as paragraph text because it lives inside containers that
// already define their own heading structure.
const EmptyMessage: React.FC<Props> = ({message, additionalInfo, className}) => {
	return (
		<div className={cn('flex max-w-[360px] flex-col gap-2', className)}>
			<Text as="p" variant="heading-md" className="m-0 font-normal">
				{message}
			</Text>
			{additionalInfo && (
				<Text as="p" variant="body-sm" className="m-0">
					{additionalInfo}
				</Text>
			)}
		</div>
	);
};

export {EmptyMessage};
