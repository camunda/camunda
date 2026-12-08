/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import styled from 'styled-components';
import {Tag} from '@carbon/react';
import {DeleteButtonContainer as BaseDeleteButtonContainer} from '#/operate/shared/DeleteDefinition/styled';

const DeleteButtonContainer = styled(BaseDeleteButtonContainer)`
	gap: var(--cds-spacing-03);
`;

const SuspendedTag = styled(Tag)`
	&& {
		background-color: var(--cds-support-warning);
		color: #000000;
	}
`;

export {DeleteButtonContainer, SuspendedTag};
