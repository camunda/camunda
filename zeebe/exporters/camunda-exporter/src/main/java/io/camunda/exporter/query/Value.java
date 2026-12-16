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
public interface Value<T> {
  co.elastic.clients.elasticsearch._types.FieldValue toElasticsearchFieldValue();

  org.opensearch.client.opensearch._types.FieldValue toOpenSearchFieldValue();

  static Value<String> of(final String value) {
    return new StringValue(value);
  }

  static Value<Long> of(final long value) {
    return new LongValue(value);
  }
}
