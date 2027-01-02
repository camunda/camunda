/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {getIncludeIds} from './useBatchOperationMutationRequestBody';

describe('getIncludeIds', () => {
  it('should preserve off-page selected instances alongside visible running instances', () => {
    const selectedIds = ['offpage-1', 'offpage-2', 'visible-1', 'visible-2'];
    const visibleIds = ['visible-1', 'visible-2', 'visible-3'];
    const visibleRunningIds = ['visible-1', 'visible-2', 'visible-3'];

    expect(getIncludeIds(selectedIds, visibleIds, visibleRunningIds)).toEqual([
      'offpage-1',
      'offpage-2',
      'visible-1',
      'visible-2',
    ]);
  });

  it('should exclude visible non-running instances while keeping visible running and off-page selections', () => {
    const selectedIds = ['offpage-1', 'visible-running', 'visible-finished'];
    const visibleIds = ['visible-running', 'visible-finished'];
    const visibleRunningIds = ['visible-running'];

    expect(getIncludeIds(selectedIds, visibleIds, visibleRunningIds)).toEqual([
      'offpage-1',
      'visible-running',
    ]);
  });

  it('should fall back to selectedIds when all selected visible instances have finished', () => {
    const selectedIds = ['visible-finished-1', 'visible-finished-2'];
    const visibleIds = ['visible-finished-1', 'visible-finished-2', 'unticked'];
    const visibleRunningIds = ['unticked'];

    expect(getIncludeIds(selectedIds, visibleIds, visibleRunningIds)).toEqual([
      'visible-finished-1',
      'visible-finished-2',
    ]);
  });

  it('should return an empty array when no instances are selected', () => {
    expect(getIncludeIds([], ['visible-1'], ['visible-1'])).toEqual([]);
  });
});
