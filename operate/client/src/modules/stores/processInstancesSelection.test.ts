/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {processInstancesSelectionStore} from './processInstancesSelection';

describe('ProcessInstancesSelection - checkedProcessInstanceIds', () => {
  beforeEach(() => {
    processInstancesSelectionStore.reset();
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 4,
      visibleIds: ['1', '2', '3', '4'],
      visibleRunningIds: ['1', '3', '4'],
    });
  });

  afterEach(() => {
    processInstancesSelectionStore.reset();
  });

  it('should return selectedProcessInstanceIds when selectionMode is INCLUDE', () => {
    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: ['1', '3'],
      selectionMode: 'INCLUDE',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual(['1', '3']);
  });

  it('should return all process instance IDs minus selectedProcessInstanceIds when selectionMode is EXCLUDE', () => {
    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: ['1', '3'],
      selectionMode: 'EXCLUDE',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual(['2', '4']);
  });

  it('should return all process instance IDs when selectionMode is ALL', () => {
    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: [],
      selectionMode: 'ALL',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual(['1', '2', '3', '4']);
  });

  it('should handle an empty processInstances array', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 0,
      visibleIds: [],
      visibleRunningIds: [],
    });

    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: ['1', '3'],
      selectionMode: 'EXCLUDE',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual([]);
  });

  it('should handle an empty selectedProcessInstanceIds array', () => {
    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: [],
      selectionMode: 'EXCLUDE',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual(['1', '2', '3', '4']);
  });

  it('should handle when selectionMode is INCLUDE and selectedProcessInstanceIds is empty', () => {
    processInstancesSelectionStore.state = {
      selectedProcessInstanceIds: [],
      selectionMode: 'INCLUDE',
    };

    const result = processInstancesSelectionStore.checkedProcessInstanceIds;
    expect(result).toEqual([]);
  });
});

describe('ProcessInstancesSelection - isSelectedProcessInstanceCountTruncated', () => {
  afterEach(() => {
    processInstancesSelectionStore.reset();
  });

  it('should be false in INCLUDE mode even when there are more total items', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 3,
      hasMoreTotalProcessInstances: true,
      visibleIds: ['1', '2', '3'],
      visibleRunningIds: ['1', '2', '3'],
    });
    processInstancesSelectionStore.selectProcessInstance('1');

    expect(
      processInstancesSelectionStore.isSelectedProcessInstanceCountTruncated,
    ).toBe(false);
  });

  it('should be true in ALL mode when there are more total items', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 3,
      hasMoreTotalProcessInstances: true,
      visibleIds: ['1', '2', '3'],
      visibleRunningIds: ['1', '2', '3'],
    });
    processInstancesSelectionStore.selectAllProcessInstances();

    expect(
      processInstancesSelectionStore.isSelectedProcessInstanceCountTruncated,
    ).toBe(true);
  });

  it('should be true in EXCLUDE mode when there are more total items', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 3,
      hasMoreTotalProcessInstances: true,
      visibleIds: ['1', '2', '3'],
      visibleRunningIds: ['1', '2', '3'],
    });
    processInstancesSelectionStore.selectAllProcessInstances();
    processInstancesSelectionStore.selectProcessInstance('1');

    expect(
      processInstancesSelectionStore.isSelectedProcessInstanceCountTruncated,
    ).toBe(true);
  });

  it('should be false in ALL mode when there are no more total items', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 3,
      hasMoreTotalProcessInstances: false,
      visibleIds: ['1', '2', '3'],
      visibleRunningIds: ['1', '2', '3'],
    });
    processInstancesSelectionStore.selectAllProcessInstances();

    expect(
      processInstancesSelectionStore.isSelectedProcessInstanceCountTruncated,
    ).toBe(false);
  });
});

describe('ProcessInstancesSelection - auto-switch to ALL mode', () => {
  beforeEach(() => {
    processInstancesSelectionStore.reset();
    processInstancesSelectionStore.init();
  });

  afterEach(() => {
    processInstancesSelectionStore.reset();
  });

  it('should not switch to ALL mode when ticked instances finish and remaining row count equals ticked count', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 4,
      hasMoreTotalProcessInstances: false,
      visibleIds: ['1', '2', '3', '4'],
      visibleRunningIds: ['1', '2', '3', '4'],
    });
    processInstancesSelectionStore.selectProcessInstance('1');
    processInstancesSelectionStore.selectProcessInstance('2');

    // Ticked instances 1 and 2 finish while the batch dialog is open, leaving 2 unticked rows
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 2,
      hasMoreTotalProcessInstances: false,
      visibleIds: ['3', '4'],
      visibleRunningIds: ['3', '4'],
    });

    expect(processInstancesSelectionStore.state.selectionMode).toBe('INCLUDE');
    expect(
      processInstancesSelectionStore.state.selectedProcessInstanceIds,
    ).toEqual(['1', '2']);
  });

  it('should switch to ALL mode when every visible instance is individually selected', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 2,
      hasMoreTotalProcessInstances: false,
      visibleIds: ['1', '2'],
      visibleRunningIds: ['1', '2'],
    });
    processInstancesSelectionStore.selectProcessInstance('1');
    processInstancesSelectionStore.selectProcessInstance('2');

    expect(processInstancesSelectionStore.state.selectionMode).toBe('ALL');
    expect(
      processInstancesSelectionStore.state.selectedProcessInstanceIds,
    ).toEqual([]);
  });

  it('should not switch to ALL mode when total count is truncated even if all selected instances are visible', () => {
    processInstancesSelectionStore.setRuntime({
      totalProcessInstancesCount: 2,
      hasMoreTotalProcessInstances: true,
      visibleIds: ['1', '2'],
      visibleRunningIds: ['1', '2'],
    });
    processInstancesSelectionStore.selectProcessInstance('1');
    processInstancesSelectionStore.selectProcessInstance('2');

    expect(processInstancesSelectionStore.state.selectionMode).toBe('INCLUDE');
    expect(
      processInstancesSelectionStore.state.selectedProcessInstanceIds,
    ).toEqual(['1', '2']);
  });
});
