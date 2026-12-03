/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

const openedTaskKeys = new Set<string>();

/**
 * Remembers that the case worker saw a task during this visit of the case, so that the case page does not
 * open it again after the case worker closes it, or while the searches still return it as open after its
 * completion.
 */
function markCaseTaskOpened(userTaskKey: string) {
	openedTaskKeys.add(userTaskKey);
}

function wasCaseTaskOpened(userTaskKey: string) {
	return openedTaskKeys.has(userTaskKey);
}

/** Ends the visit of a case: the next visit opens the single task of the stage again. */
function forgetOpenedCaseTasks() {
	openedTaskKeys.clear();
}

export {forgetOpenedCaseTasks, markCaseTaskOpened, wasCaseTaskOpened};
