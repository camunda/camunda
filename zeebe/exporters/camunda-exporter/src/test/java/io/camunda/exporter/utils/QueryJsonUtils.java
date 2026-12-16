/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.utils;

import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * Serializes Elasticsearch and OpenSearch queries to pretty-printed JSON with object keys sorted,
 * so tests can compare them against one expected JSON text regardless of client field order.
 */
public final class QueryJsonUtils {

  private static final ObjectMapper OBJECT_MAPPER =
      new ObjectMapper()
          .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
          .enable(SerializationFeature.INDENT_OUTPUT);
  private static final JacksonJsonpMapper JSONP_MAPPER = new JacksonJsonpMapper();

  private QueryJsonUtils() {}

  public static String toNormalisedJson(
      final co.elastic.clients.elasticsearch._types.query_dsl.Query query) {
    return normalise(JsonpUtils.toJsonString(query, JSONP_MAPPER));
  }

  public static String toNormalisedJson(
      final org.opensearch.client.opensearch._types.query_dsl.Query query) {
    return normalise(query.toJsonString());
  }

  private static String normalise(final String json) {
    try {
      return OBJECT_MAPPER.writeValueAsString(OBJECT_MAPPER.readValue(json, Map.class));
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }
}
