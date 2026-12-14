/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

const STICKY_LAST_COLUMN_CLASS_NAME =
	'[&_td:last-child:not(:first-child)]:shadow-[inset_1px_0_0_var(--border)] [&_td:last-child:not(:first-child)]:sticky [&_td:last-child:not(:first-child)]:right-0 [&_td:last-child:not(:first-child)]:z-[1] [&_td:last-child:not(:first-child)]:bg-[var(--neutral-background-subtle)] [&_tr:hover_td:last-child:not(:first-child)]:bg-[var(--neutral-background-medium)] [&_th:last-child:not(:first-child)]:shadow-[inset_1px_0_0_var(--border),inset_0_-1px_0_var(--border)]! [&_th:last-child:not(:first-child)]:sticky [&_th:last-child:not(:first-child)]:right-0 [&_th:last-child:not(:first-child)]:z-10 [&_th:last-child:not(:first-child)]:bg-[var(--neutral-background-medium)]';

export {STICKY_LAST_COLUMN_CLASS_NAME};
