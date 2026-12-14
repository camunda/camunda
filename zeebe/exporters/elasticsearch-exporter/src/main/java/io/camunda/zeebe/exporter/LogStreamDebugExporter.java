/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.exporter.api.context.ScheduledTask;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;

/**
 * Debug only exporter. It writes every record of the log stream, without any filter, to one
 * Elasticsearch or OpenSearch index per partition ({@code <index>-<partitionId>}). The document id
 * is {@code <runStamp>-<position>}, so a filter on {@code runStamp} and a sort on {@code position}
 * gives the log order of a partition for one broker run.
 *
 * <p>Each document holds the record metadata and the most useful value fields as top level fields,
 * and the complete record JSON in {@code record} (stored, not indexed).
 *
 * <p>Arguments: {@code url} (default {@code http://localhost:9200}), {@code index} (default {@code
 * zeebe-log-stream-debug}), {@code bulksize} (default 100), {@code flushms} (default 1000).
 */
public final class LogStreamDebugExporter implements Exporter {

  private static final ObjectMapper MAPPER = new ObjectMapper();

  /**
   * Set one time when the class is loaded, so all partitions of one broker run share it. It is part
   * of the document id, so the records of a new run never overwrite the records of an earlier run.
   */
  private static final String RUN_STAMP =
      LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"));

  /** Value fields that are copied to the top level of the document when the value has them. */
  private static final List<String> VALUE_FIELDS =
      List.of(
          "storageOrdinal",
          "processInstanceKey",
          "rootProcessInstanceKey",
          "parentProcessInstanceKey",
          "parentElementInstanceKey",
          "elementInstanceKey",
          "flowScopeKey",
          "scopeKey",
          "processDefinitionKey",
          "bpmnProcessId",
          "elementId",
          "bpmnElementType",
          "bpmnEventType",
          "tenantId",
          "jobKey",
          "userTaskKey",
          "batchOperationKey",
          "decisionKey",
          "decisionInstanceKey");

  private static final String INDEX_BODY =
      """
      {
        "settings": {"number_of_shards": 1, "number_of_replicas": 0},
        "mappings": {
          "dynamic_templates": [
            {"strings": {"match_mapping_type": "string", "mapping": {"type": "keyword", "ignore_above": 1024}}}
          ],
          "properties": {
            "timestamp": {"type": "date"},
            "exportedAt": {"type": "date"},
            "record": {"type": "object", "enabled": false}
          }
        }
      }
      """;

  private final StringBuilder bulk = new StringBuilder();
  private int pending;
  private long lastBufferedPosition = -1;
  private boolean indexCreated;

  private Context context;
  private Logger log;
  private String url;
  private String indexPrefix;
  private String indexName;
  private int bulkSize;
  private Duration flushInterval;

  private Controller controller;
  private HttpClient httpClient;
  private ScheduledTask flushTask;

  @Override
  public void configure(final Context context) {
    this.context = context;
    log = context.getLogger();
    final Map<String, Object> args = context.getConfiguration().getArguments();
    url = argument(args, "url", "http://localhost:9200").replaceAll("/+$", "");
    indexPrefix = argument(args, "index", "zeebe-log-stream-debug");
    bulkSize = Integer.parseInt(argument(args, "bulksize", "100"));
    flushInterval = Duration.ofMillis(Long.parseLong(argument(args, "flushms", "1000")));
  }

  @Override
  public void open(final Controller controller) {
    this.controller = controller;
    httpClient = HttpClient.newHttpClient();
    indexName = indexPrefix + "-" + context.getPartitionId();
    flushTask = controller.scheduleCancellableTask(flushInterval, this::flushAndReschedule);
    log.info("Log stream debug exporter writes all records to {}/{}", url, indexName);
  }

  @Override
  public void close() {
    if (flushTask != null) {
      flushTask.cancel();
    }
    try {
      flush();
    } catch (final RuntimeException e) {
      log.warn("Failed to flush {} records on close", pending, e);
    }
    if (httpClient != null) {
      httpClient.close();
    }
  }

  @Override
  public void export(final Record<?> record) {
    // a record is delivered again when a flush fails, it must not go into the bulk twice
    if (record.getPosition() > lastBufferedPosition) {
      bulk.append("{\"index\":{\"_index\":\"")
          .append(indexName)
          .append("\",\"_id\":\"")
          .append(RUN_STAMP)
          .append('-')
          .append(record.getPosition())
          .append("\"}}\n")
          .append(toDocument(record))
          .append('\n');
      lastBufferedPosition = record.getPosition();
      pending++;
    }

    if (pending >= bulkSize) {
      flush();
    }
  }

  private String toDocument(final Record<?> record) {
    try {
      final ObjectNode recordJson = (ObjectNode) MAPPER.readTree(record.toJson());
      final ObjectNode document = MAPPER.createObjectNode();

      document.put("runStamp", RUN_STAMP);
      document.put("partitionId", record.getPartitionId());
      document.put("position", record.getPosition());
      document.put("sourceRecordPosition", record.getSourceRecordPosition());
      // keys are written as text, a long above 2^53 loses precision in Kibana
      document.put("key", String.valueOf(record.getKey()));
      document.put("timestamp", record.getTimestamp());
      document.put("exportedAt", context.clock().millis());
      document.put("recordType", record.getRecordType().name());
      document.put("valueType", record.getValueType().name());
      document.put("recordClass", record.getValue().getClass().getSimpleName());
      document.put("intent", record.getIntent().name());
      if (record.getRecordType() == RecordType.COMMAND_REJECTION) {
        document.put("rejectionType", String.valueOf(record.getRejectionType()));
        document.put("rejectionReason", record.getRejectionReason());
      }
      document.put("recordVersion", record.getRecordVersion());
      document.put("brokerVersion", record.getBrokerVersion());
      document.put("operationReference", String.valueOf(record.getOperationReference()));
      document.put("batchOperationReference", String.valueOf(record.getBatchOperationReference()));

      final JsonNode value = recordJson.path("value");
      for (final String field : VALUE_FIELDS) {
        final JsonNode node = value.get(field);
        if (node != null && node.isValueNode() && !node.isNull()) {
          if (field.endsWith("Key")) {
            document.put(field, node.asText());
          } else {
            document.set(field, node);
          }
        }
      }

      document.set("record", recordJson);
      return MAPPER.writeValueAsString(document);
    } catch (final JsonProcessingException e) {
      throw new UncheckedIOException(e);
    }
  }

  private void flushAndReschedule() {
    try {
      flush();
    } catch (final RuntimeException e) {
      log.warn("Failed to flush {} records to {}, will try again", pending, indexName, e);
    }
    flushTask = controller.scheduleCancellableTask(flushInterval, this::flushAndReschedule);
  }

  private void flush() {
    if (pending == 0) {
      return;
    }
    createIndexIfAbsent();

    final HttpResponse<String> response =
        send(
            "POST",
            "/_bulk?filter_path=errors,items.*.error",
            bulk.toString(),
            "application/x-ndjson");
    if (response.statusCode() >= 300 || hasBulkErrors(response.body())) {
      throw new IllegalStateException(
          "Bulk request to %s failed with status %d: %s"
              .formatted(indexName, response.statusCode(), response.body()));
    }

    bulk.setLength(0);
    pending = 0;
    controller.updateLastExportedRecordPosition(lastBufferedPosition);
  }

  private void createIndexIfAbsent() {
    if (indexCreated) {
      return;
    }
    final HttpResponse<String> response =
        send("PUT", "/" + indexName, INDEX_BODY, "application/json");
    final boolean exists =
        response.statusCode() == 400
            && response.body().contains("resource_already_exists_exception");
    if (response.statusCode() >= 300 && !exists) {
      throw new IllegalStateException(
          "Failed to create index %s, status %d: %s"
              .formatted(indexName, response.statusCode(), response.body()));
    }
    indexCreated = true;
  }

  private boolean hasBulkErrors(final String responseBody) {
    try {
      return MAPPER.readTree(responseBody).path("errors").asBoolean(true);
    } catch (final JsonProcessingException e) {
      return true;
    }
  }

  private HttpResponse<String> send(
      final String method, final String path, final String body, final String contentType) {
    final HttpRequest request =
        HttpRequest.newBuilder(URI.create(url + path))
            .timeout(Duration.ofSeconds(30))
            .header("Content-Type", contentType)
            .method(method, BodyPublishers.ofString(body))
            .build();
    try {
      return httpClient.send(request, BodyHandlers.ofString());
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while sending a request to " + url, e);
    }
  }

  /** Argument keys from environment variables arrive in lower case, so the lookup ignores case. */
  private static String argument(
      final Map<String, Object> args, final String name, final String defaultValue) {
    if (args == null) {
      return defaultValue;
    }
    return args.entrySet().stream()
        .filter(entry -> entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null)
        .map(entry -> String.valueOf(entry.getValue()))
        .findFirst()
        .orElse(defaultValue);
  }
}
