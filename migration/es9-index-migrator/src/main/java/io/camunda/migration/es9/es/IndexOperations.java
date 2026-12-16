/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.es;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.HealthStatus;
import co.elastic.clients.elasticsearch._types.Slices;
import co.elastic.clients.elasticsearch._types.SlicesCalculation;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.indices.Alias;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.transport.rest5_client.low_level.ResponseException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.migration.es9.MigratorSettings;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import jakarta.json.JsonArray;
import java.io.IOException;
import java.io.StringReader;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Elasticsearch calls that rewrite an index through a temporary copy, each through the {@link
 * Retrier}, and the waits on the reindex task and on the index health.
 */
@NullMarked
public final class IndexOperations {

  private static final Logger LOG = LoggerFactory.getLogger(IndexOperations.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private final ThrottledLogger throttledLog = new ThrottledLogger(LOG, Duration.ofMinutes(1));
  private final ElasticsearchClient client;
  private final Retrier retrier;
  private final Time waitSlice;
  private final Duration greenTimeout;
  private final Clock clock;

  public IndexOperations(
      final ElasticsearchClient client, final Retrier retrier, final MigratorSettings settings) {
    this(client, retrier, settings, Clock.systemUTC());
  }

  IndexOperations(
      final ElasticsearchClient client,
      final Retrier retrier,
      final MigratorSettings settings,
      final Clock clock) {
    this.clock = clock;
    this.client = client;
    this.retrier = retrier;
    waitSlice = Time.of(t -> t.time(settings.waitSlice().toMillis() + "ms"));
    greenTimeout = settings.greenTimeout();
  }

  public IndexState read(final String index) throws IOException {
    final var state =
        retrier.call("read " + index, () -> client.indices().get(g -> g.index(index))).get(index);
    if (state == null) {
      throw new IllegalStateException("Elasticsearch returned no state for index " + index);
    }
    return state;
  }

  /**
   * @param settings the settings as the JSON body of the creation
   */
  public void create(final String index, final String settings, final TypeMapping mappings)
      throws IOException {
    retrier.callNonIdempotent(
        "create " + index,
        () ->
            client
                .indices()
                .create(
                    c ->
                        c.index(index)
                            .settings(s -> s.withJson(new StringReader(settings)))
                            .mappings(mappings)));
  }

  /**
   * Makes the acknowledged writes searchable. A refresh that failed on a shard is retried, as a
   * refresh may be repeated and the shard may be relocating or recovering.
   */
  public void refresh(final String index) throws IOException {
    retrier.call(
        "refresh " + index,
        () -> {
          final var shards =
              Objects.requireNonNull(
                  client.indices().refresh(r -> r.index(index)).shards(),
                  "Elasticsearch returned no shard statistics for the refresh of " + index);
          if (shards.failed().intValue() > 0) {
            throw new IOException(
                "the refresh of " + index + " failed on " + shards.failed() + " shards");
          }
          return shards;
        });
  }

  /** Reindexes the source into the destination and waits for the task to complete. */
  public void reindex(final String source, final String destination) throws IOException {
    final var opaqueId = "es9-migration-" + source;
    final var options =
        client._transportOptions().toBuilder().setHeader("X-Opaque-Id", opaqueId).build();
    final var taskId =
        retrier.callNonIdempotent(
            "start the reindex of " + source,
            () ->
                Objects.requireNonNull(
                    client
                        .withTransportOptions(options)
                        .reindex(
                            r ->
                                r.source(s -> s.index(source))
                                    .dest(d -> d.index(destination))
                                    .slices(Slices.of(s -> s.computed(SlicesCalculation.Auto)))
                                    .waitForCompletion(false))
                        .task(),
                    "Elasticsearch returned no task for the reindex of " + source));

    LOG.info("reindexing {} into {} as task {}", source, destination, taskId);

    while (true) {
      final var task = awaitTask(taskId);
      if (task != null && task.completed()) {
        LOG.info("reindex task {} completed", taskId);
        if (task.error() != null || hasFailures(task.response())) {
          throw new IllegalStateException(
              "the reindex of " + source + " failed: " + task.error() + " " + task.response());
        }
        return;
      }
      throttledLog.info("the reindex of {} is still running", source);
    }
  }

  /**
   * Waits on Elasticsearch for the task to complete, so that it is seen the moment it is done. The
   * wait is one slice long, shorter than the HTTP client's socket timeout; Elasticsearch answers a
   * slice that ran out with a 500 {@code timeout_exception}, which only means not yet.
   *
   * @return the task, or null if the slice ran out
   */
  private @Nullable GetTasksResponse awaitTask(final String taskId) throws IOException {
    try {
      return retrier.call(
          "wait for task " + taskId,
          () ->
              client.tasks().get(g -> g.taskId(taskId).waitForCompletion(true).timeout(waitSlice)));
    } catch (final ResponseException e) {
      // the client throws the low-level exception for this status, the message carries the body
      if (e.getResponse().getStatusCode() == 500
          && String.valueOf(e.getMessage()).contains("\"timeout_exception\"")) {
        return null;
      }
      throw e;
    }
  }

  static boolean hasFailures(final @Nullable JsonData response) {
    if (response == null) {
      return false;
    }
    final JsonArray failures = response.toJson().asJsonObject().getJsonArray("failures");
    return failures != null && !failures.isEmpty();
  }

  public void putSetting(final String index, final String key, final String value)
      throws IOException {
    // the reader is consumed by a request, so each attempt needs its own
    retrier.call(
        "set " + key + " of " + index,
        () ->
            client
                .indices()
                .putSettings(
                    p ->
                        p.index(index)
                            .settings(
                                s ->
                                    s.withJson(
                                        new StringReader("{\"" + key + "\":\"" + value + "\"}")))));
  }

  /** Waits for the index to be green, slice by slice, until the timeout is spent. */
  public void awaitGreen(final String index) throws IOException {
    final var deadline = clock.instant().plus(greenTimeout);
    while (true) {
      final var health =
          retrier.call(
              "wait for " + index,
              () ->
                  client
                      .cluster()
                      .health(
                          h ->
                              h.index(index).waitForStatus(HealthStatus.Green).timeout(waitSlice)));
      if (!health.timedOut()) {
        return;
      }
      throttledLog.info("{} is not green yet", index);
      if (clock.instant().isAfter(deadline)) {
        throw new IllegalStateException(index + " is not green after " + greenTimeout);
      }
    }
  }

  /** {@code _meta} is replaced as a whole, so the caller passes every entry that must stay. */
  public void writeMeta(final String index, final Map<String, JsonData> meta) throws IOException {
    retrier.call(
        "write the marker of " + index,
        () -> client.indices().putMapping(m -> m.index(index).withJson(metaBody(meta))));
  }

  /** Built as JSON because the typed request leaves out an empty {@code _meta}, which clears it. */
  static StringReader metaBody(final Map<String, JsonData> meta) {
    final var body = JSON.createObjectNode();
    final var entries = body.putObject("_meta");
    try {
      for (final var entry : meta.entrySet()) {
        entries.set(entry.getKey(), JSON.readTree(entry.getValue().toJson().toString()));
      }
    } catch (final IOException e) {
      throw new IllegalStateException("cannot write the marker", e);
    }
    return new StringReader(body.toString());
  }

  /** Clones the index to the target with the settings and aliases. */
  public void clone(
      final String index,
      final String target,
      final Map<String, JsonData> settings,
      final Map<String, Alias> aliases)
      throws IOException {
    retrier.callNonIdempotent(
        "clone " + index,
        () ->
            client
                .indices()
                .clone(c -> c.index(index).target(target).settings(settings).aliases(aliases)));
  }
}
