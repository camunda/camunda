/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {useEffect, useMemo} from 'react';
import type {CaseData} from '#/tasklist/modules/case-details/caseData';
import {CaseWorkCard} from '#/tasklist/modules/case-details/components/CaseWorkCard';
import {getCaseView} from '#/tasklist/modules/case-details/getCaseView';
import {markCaseTaskOpened, wasCaseTaskOpened} from '#/tasklist/modules/case-details/openedCaseTasks';
import {useCaseWork} from '#/tasklist/modules/case-details/useCaseWork';

// Activities that create user tasks: the case worker opens the task after the activation.
const ACTIVITIES_WITH_TASKS = new Set(['userTask', 'subProcess', 'adHocSubProcess']);

type Props = CaseData & {
	onOpenTask: (userTaskKey: string, options?: {replace?: boolean}) => void;
};

const TasklistCaseTasksPage: React.FC<Props> = ({
	onOpenTask,
	currentUser,
	processInstance,
	xml,
	elementInstances,
	userTasks,
	caseVariables,
}) => {
	const {model, currentStage, work} = useMemo(
		() => getCaseView({processInstance, xml, elementInstances, userTasks, caseVariables}),
		[processInstance, xml, elementInstances, userTasks, caseVariables],
	);
	const stageInstanceKey = currentStage?.elementInstanceKey ?? null;
	const caseWork = useCaseWork({caseRef: processInstance, onOpenTask});
	const [onlyTask] = work.tasks;
	// A stage with a single open task opens it, so that the case worker does not have to pick it.
	const autoOpenTaskKey =
		processInstance.state === 'ACTIVE' &&
		currentStage !== null &&
		caseWork.status === 'idle' &&
		work.tasks.length === 1 &&
		onlyTask !== undefined &&
		onlyTask.userTask !== null &&
		!wasCaseTaskOpened(onlyTask.userTask.userTaskKey)
			? onlyTask.userTask.userTaskKey
			: null;

	useEffect(() => {
		if (autoOpenTaskKey !== null) {
			markCaseTaskOpened(autoOpenTaskKey);
			onOpenTask(autoOpenTaskKey, {replace: true});
		}
	}, [autoOpenTaskKey, onOpenTask]);

	if (autoOpenTaskKey !== null) {
		return null;
	}

	return (
		<CaseWorkCard
			caseState={processInstance.state}
			stageName={currentStage?.stage.name ?? null}
			isStageBlocked={currentStage?.state === 'incident'}
			work={work}
			currentUsername={currentUser.username}
			caseWorkStatus={caseWork.status}
			openingElementId={caseWork.openingElementId}
			onOpenTask={onOpenTask}
			onStartTask={(elementId) => {
				if (stageInstanceKey !== null) {
					caseWork.openActivity({
						stageInstanceKey,
						elementId,
						expectsUserTask: ACTIVITIES_WITH_TASKS.has(model.elementTypes.get(elementId) ?? ''),
						knownTaskKeys: userTasks.map(({userTaskKey}) => userTaskKey),
						knownElementInstanceKeys: elementInstances.map(({elementInstanceKey}) => elementInstanceKey),
					});
				}
			}}
			onCompleteStage={() => {
				if (work.completion !== null && stageInstanceKey !== null) {
					caseWork.completeStage({
						stageInstanceKey,
						stageIds: model.stages.map(({id}) => id),
						completion: work.completion,
					});
				}
			}}
		/>
	);
};

export {TasklistCaseTasksPage};
