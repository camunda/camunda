/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {AuditLog} from '@camunda/camunda-api-zod-schemas/8.11/audit-log';
import {spaceAndCapitalize} from '#/operate/shared/utils/spaceAndCapitalize';
import {OperationsLogResultIcon} from '#/operate/shared/OperationsLogDetailsModal/OperationsLogResultIcon';
import {OperationLogName} from '#/operate/pages/OperationsLog/styled';

type Props = {
	item: AuditLog;
};

const CellResult: React.FC<Props> = ({item}) => {
	return (
		<OperationLogName>
			<OperationsLogResultIcon state={item.result} data-testid={`${item.auditLogKey}-icon`} />
			<span className="cds--visually-hidden">{spaceAndCapitalize(item.result)}</span>
		</OperationLogName>
	);
};

export {CellResult};
