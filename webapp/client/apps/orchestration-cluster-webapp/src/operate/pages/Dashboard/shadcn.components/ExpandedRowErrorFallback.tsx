/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useLayoutEffect} from 'react';
import {useExpansionRefreshToken} from '#/operate/pages/Dashboard/shadcn.components/ExpansionRefreshTokenContext';

type Props = {message: string};

const ExpandedRowErrorFallback: React.FC<Props> = ({message}) => {
	const {onDetailContentChange} = useExpansionRefreshToken();

	useLayoutEffect(() => {
		onDetailContentChange();
	}, [onDetailContentChange]);

	return (
		<p role="alert" className="py-1 text-sm text-danger-foreground-strong">
			{message}
		</p>
	);
};

export {ExpandedRowErrorFallback};
