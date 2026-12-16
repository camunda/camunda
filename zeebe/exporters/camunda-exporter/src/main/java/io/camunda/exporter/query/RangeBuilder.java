/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.query;

import org.jspecify.annotations.NullMarked;

@NullMarked
public interface RangeBuilder<T> {
  RangeBuilder<T> gte(T value);

  RangeBuilder<T> gt(T value);

  RangeBuilder<T> lte(T value);

  RangeBuilder<T> lt(T value);

  QueryExpr build();
}
