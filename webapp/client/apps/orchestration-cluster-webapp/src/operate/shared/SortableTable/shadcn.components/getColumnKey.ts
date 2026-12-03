/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {DataTableColumn} from '@camunda/design-system';

function getColumnKey<TRow>(column: DataTableColumn<TRow>) {
	if (typeof column.id === 'string') {
		return column.id;
	}

	return 'accessorKey' in column && typeof column.accessorKey === 'string' ? column.accessorKey : undefined;
}

export {getColumnKey};
