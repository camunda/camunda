/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.opensearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import io.camunda.zeebe.protocol.record.ValueType;
import java.util.EnumMap;
import java.util.Map;

@JsonIgnoreProperties(ignoreUnknown = true)
public final class OpensearchExporterMetadata {

  private Map<ValueType, Long> recordCountersByValueType = new EnumMap<>(ValueType.class);

  public Map<ValueType, Long> getRecordCountersByValueType() {
    return recordCountersByValueType;
  }

  @JsonDeserialize(as = EnumMap.class)
  public void setRecordCountersByValueType(final Map<ValueType, Long> recordCountersByValueType) {
    this.recordCountersByValueType = recordCountersByValueType;
  }
}
