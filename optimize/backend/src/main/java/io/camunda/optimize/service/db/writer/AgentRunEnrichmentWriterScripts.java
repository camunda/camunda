/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.writer;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.optimize.service.db.schema.index.AgentRunIndex;
import java.util.Map;
import org.springframework.stereotype.Component;

/** What the Elasticsearch and OpenSearch writers of the enrichment job share. */
@Component
public class AgentRunEnrichmentWriterScripts {

  /** Removes the enrichment time, so the enrichment job reads the run again. */
  public static final String REMOVE_ENRICHED_AT =
      "ctx._source.remove('" + AgentRunIndex.ENRICHED_AT + "')";

  /** How often the removal is tried while it conflicts with concurrent writes. */
  public static final int MAX_REMOVE_ATTEMPTS = 3;

  private static final TypeReference<Map<String, Object>> DOCUMENT = new TypeReference<>() {};

  private final ObjectMapper objectMapper;

  public AgentRunEnrichmentWriterScripts(final ObjectMapper objectMapper) {
    this.objectMapper = objectMapper;
  }

  /**
   * Converts the fields of a partial update to plain JSON values with Optimize's object mapper, so
   * dates are written in the format the index mapping expects.
   */
  public Map<String, Object> toDocument(final Map<String, Object> fields) {
    return objectMapper.convertValue(fields, DOCUMENT);
  }
}
