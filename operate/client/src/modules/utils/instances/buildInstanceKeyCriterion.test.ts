/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */

import {buildInstanceKeyCriterion} from './buildInstanceKeyCriterion';

describe('buildInstanceKeyCriterion', () => {
  it('returns undefined when both arrays are empty/omitted', () => {
    expect(buildInstanceKeyCriterion()).toBeUndefined();
    expect(buildInstanceKeyCriterion([], [])).toBeUndefined();
  });

  it('maps includeIds to $in', () => {
    expect(buildInstanceKeyCriterion(['1', '2'], [])).toEqual({
      $in: ['1', '2'],
    });
  });

  it('maps excludeIds to $notIn', () => {
    expect(buildInstanceKeyCriterion([], ['3', '4'])).toEqual({
      $notIn: ['3', '4'],
    });
  });

  it('combines includeIds and excludeIds', () => {
    expect(buildInstanceKeyCriterion(['1', '2'], ['3'])).toEqual({
      $in: ['1', '2'],
      $notIn: ['3'],
    });
  });

  it('should add excludeIds to the base filter', () => {
    expect(
      buildInstanceKeyCriterion([], ['3'], {$in: ['1', '2', '3']}),
    ).toEqual({$in: ['1', '2', '3'], $notIn: ['3']});
    expect(buildInstanceKeyCriterion([], ['3'], '1')).toEqual({
      $eq: '1',
      $notIn: ['3'],
    });
  });

  it('should replace the keys of the base filter with includeIds', () => {
    expect(
      buildInstanceKeyCriterion(['1'], [], {$in: ['1', '2', '3']}),
    ).toEqual({$in: ['1']});
  });

  it('should keep includeIds when the base filter has the same key with leading zeros', () => {
    expect(
      buildInstanceKeyCriterion(['2251799813685543'], [], {
        $in: ['02251799813685543', '2251799813685544'],
      }),
    ).toEqual({$in: ['2251799813685543']});
  });

  it('handles single-element arrays', () => {
    expect(buildInstanceKeyCriterion(['only'], ['x'])).toEqual({
      $in: ['only'],
      $notIn: ['x'],
    });
  });
});
