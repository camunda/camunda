/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import type {TFunction} from 'i18next';
import type {ProcessInstanceComment} from '@camunda/camunda-api-zod-schemas/8.11';

function getCommentCreator(t: TFunction, {creatorId, creatorType}: ProcessInstanceComment): string {
	if (creatorId === null) {
		return t('tasklist.caseCommentsUnknownCreator');
	}

	return creatorType === 'CLIENT' ? t('tasklist.caseCommentsClientCreator', {clientId: creatorId}) : creatorId;
}

export {getCommentCreator};
