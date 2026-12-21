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
record StringValue(String value) implements Value<String> {
  @Override
  public co.elastic.clients.elasticsearch._types.FieldValue toElasticsearchFieldValue() {
    return co.elastic.clients.elasticsearch._types.FieldValue.of(value);
  }

  @Override
  public org.opensearch.client.opensearch._types.FieldValue toOpenSearchFieldValue() {
    return org.opensearch.client.opensearch._types.FieldValue.of(value);
  }
}
