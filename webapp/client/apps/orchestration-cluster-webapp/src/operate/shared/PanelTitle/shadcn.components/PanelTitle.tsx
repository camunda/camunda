/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {Heading} from '@camunda/design-system';
import {cn} from '#/shared/cn';

type Props = {
	icon?: React.ComponentType<React.SVGProps<SVGSVGElement>>;
	isCollapsed?: boolean;
	className?: string;
	titleAttribute?: string;
	children?: React.ReactNode;
};

// heading-xs already matches this title styling, so no weight override is needed.
const PanelTitle: React.FC<Props> = ({icon: Icon, isCollapsed = false, className, titleAttribute, children}) => {
	return (
		<Heading
			as="h2"
			variant="heading-xs"
			title={titleAttribute}
			className={cn('m-0 flex items-center gap-2 text-foreground', className)}
		>
			{Icon !== undefined && <Icon aria-hidden="true" focusable="false" className="size-4 shrink-0" />}
			{isCollapsed ? <span className="sr-only">{children}</span> : children}
		</Heading>
	);
};

export {PanelTitle};
