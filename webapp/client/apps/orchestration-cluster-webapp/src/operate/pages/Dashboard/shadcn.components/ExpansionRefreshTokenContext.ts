/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {createContext, useContext} from 'react';

type ExpansionRefreshTokenContextValue = {
	refreshToken: number;
	expansionStartToken: number;
	refreshSessionId: string;
	onDetailContentChange: () => void;
};

const ExpansionRefreshTokenContext = createContext<ExpansionRefreshTokenContextValue>({
	refreshToken: 0,
	expansionStartToken: 0,
	refreshSessionId: 'default',
	onDetailContentChange: () => {},
});

const useExpansionRefreshToken = () => useContext(ExpansionRefreshTokenContext);

const ExpansionRefreshTokenProvider = ExpansionRefreshTokenContext.Provider;

export {ExpansionRefreshTokenProvider, useExpansionRefreshToken};
