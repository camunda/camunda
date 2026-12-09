/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.HealthStatus;
import co.elastic.clients.elasticsearch._types.Slices;
import co.elastic.clients.elasticsearch._types.SlicesCalculation;
import co.elastic.clients.elasticsearch._types.Time;
import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.indices.Alias;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.elasticsearch.tasks.GetTasksResponse;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.migration.es9.classify.PreflightChecks;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.Retrier;
import io.camunda.migration.es9.model.TmpCopy;
import io.camunda.zeebe.util.logging.ThrottledLogger;
import jakarta.json.JsonArray;
import java.io.IOException;
import java.io.StringReader;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rewrites one pre-8 index through a temporary copy, so that the index ends ES 8-created under the
 * same name. A clone keeps the creation version of its source, so the source is cloned from the
 * temporary copy, which this class creates on ES 8.
 *
 * <p>TODO: This is the happy path only: a leftover temporary copy from an earlier run, a crash
 * between the steps and concurrent writers beyond what the verification catches are not handled
 * here.
 */
@NullMarked
public final class IndexCopier {

  private static final Logger LOG = LoggerFactory.getLogger(IndexCopier.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final JacksonJsonpMapper MAPPER = new JacksonJsonpMapper();
  // For the current largest index of 218 GB at the default recovery throttle of 40 MB/s is about 90
  // minutes per replica. Set it to 4 times that to account for slower recoveries and multiple
  // replicas.
  private static final Duration GREEN_BUDGET = Duration.ofHours(6);
  // shorter than the HTTP client socket timeout, so one call never outlives the connection
  private static final String WAIT_SLICE = "20s";

  /**
   * Settings that ES derives or that belong to the old index, so the temporary copy must not
   * inherit them.
   */
  private static final List<String> NOT_COPIED_TO_TMP =
      List.of(
          "version",
          "uuid",
          "creation_date",
          "provided_name",
          "number_of_replicas",
          "blocks",
          "lifecycle");

  private final ThrottledLogger throttledLog = new ThrottledLogger(LOG, Duration.ofMinutes(1));
  private final ElasticsearchClient client;
  private final Retrier retrier;
  private final ClusterInspector inspector;
  private final IndexDeleter deleter;

  public IndexCopier(
      final ElasticsearchClient client,
      final Retrier retrier,
      final ClusterInspector inspector,
      final IndexDeleter deleter) {
    this.client = client;
    this.retrier = retrier;
    this.inspector = inspector;
    this.deleter = deleter;
  }

  /**
   * Copies the index, redoing it once when the verification fails.
   *
   * @return whether the index was rewritten; when false the index is untouched and no temporary
   *     copy is left
   */
  boolean copy(final String source) throws IOException {
    for (int attempt = 1; attempt <= 2; attempt++) {
      if (copyOnce(source)) {
        return true;
      }
      LOG.warn("the copy of {} did not verify (attempt {})", source, attempt);
    }
    return false;
  }

  private boolean copyOnce(final String source) throws IOException {
    final var tmp = PreflightChecks.TMP_PREFIX + source;
    final var state = read(source);
    final var original = new Original(source, state);

    LOG.info("copying {} through {}", source, tmp);
    final var baselines = inspector.seqNoBaselines(source);
    create(tmp, original, baselines);
    LOG.info("created {} without replicas", tmp);

    // the baselines count unrefreshed writes, which the reindex cannot read
    refresh(source);
    reindex(source, tmp);

    if (verificationFailed(source, tmp, baselines)) {
      LOG.warn("deleting {}, the copy of {} did not verify after the reindex", tmp, source);
      deleter.deleteIndex(tmp);
      return false;
    }

    setReplicas(tmp, original.replicas());
    LOG.info("waiting for {} to be green with {} replicas", tmp, original.replicas());
    awaitGreen(tmp);

    final var recorded = original.recorded(inspector.exactDocCount(tmp));
    writeMarker(tmp, original.meta, baselines, Progress.COPY_COMPLETE, recorded);
    put(tmp, "block " + tmp, "index.blocks.write", "true");
    LOG.info("write-blocked {}, verifying it against {} again", tmp, source);
    // the source kept taking writes while the copy waited for its replicas, and the copy is all
    // that is left once the source is gone
    if (verificationFailed(source, tmp, baselines)) {
      LOG.warn("deleting {}, {} changed while the copy waited for its replicas", tmp, source);
      deleter.deleteIndex(tmp);
      return false;
    }
    writeMarker(tmp, original.meta, baselines, Progress.SWAP_STARTED, recorded);

    LOG.info("deleting {}, {} holds all its documents", source, tmp);
    deleter.deleteIndex(source);

    LOG.info("cloning {} to {}", tmp, source);
    clone(tmp, original);
    LOG.info("cloned {} to {}, waiting for it to be green", tmp, source);
    awaitGreen(source);

    deleter.deleteIndex(tmp);
    LOG.info("deleted {}", tmp);

    writeMeta(source, original.meta);
    LOG.info("rewrote {} as an ES 8 index", source);
    return true;
  }

  private IndexState read(final String index) throws IOException {
    final var state =
        retrier.call("read " + index, () -> client.indices().get(g -> g.index(index))).get(index);
    if (state == null) {
      throw new IllegalStateException("Elasticsearch returned no state for index " + index);
    }
    return state;
  }

  private void create(final String tmp, final Original original, final Map<String, Long> baselines)
      throws IOException {
    final var settings = original.settingsForTmp();
    retrier.call(
        "create " + tmp,
        () ->
            client
                .indices()
                .create(
                    c ->
                        c.index(tmp)
                            .settings(s -> s.withJson(new StringReader(settings)))
                            .mappings(original.mappings())));
    writeMarker(tmp, original.meta, baselines, Progress.CREATED, Map.of());
  }

  private void refresh(final String index) throws IOException {
    retrier.call("refresh " + index, () -> client.indices().refresh(r -> r.index(index)));
  }

  private void reindex(final String source, final String tmp) throws IOException {
    final var opaqueId = "es9-migration-" + source;
    final var options =
        client._transportOptions().toBuilder().setHeader("X-Opaque-Id", opaqueId).build();
    final var taskId =
        retrier.call(
            "start the reindex of " + source,
            () ->
                Objects.requireNonNull(
                    client
                        .withTransportOptions(options)
                        .reindex(
                            r ->
                                r.source(s -> s.index(source))
                                    .dest(d -> d.index(tmp))
                                    .slices(Slices.of(s -> s.computed(SlicesCalculation.Auto)))
                                    .waitForCompletion(false))
                        .task(),
                    "Elasticsearch returned no task for the reindex of " + source));

    LOG.info("reindexing {} into {} as task {}", source, tmp, taskId);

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
              client
                  .tasks()
                  .get(
                      g ->
                          g.taskId(taskId)
                              .waitForCompletion(true)
                              .timeout(Time.of(t -> t.time(WAIT_SLICE)))));
    } catch (final ElasticsearchException e) {
      if (e.error() != null && "timeout_exception".equals(e.error().type())) {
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

  private boolean verificationFailed(
      final String source, final String tmp, final Map<String, Long> baselines) throws IOException {
    final var sourceCount = inspector.exactDocCount(source);
    final var tmpCount = inspector.exactDocCount(tmp);
    final var changed = inspector.changedSince(source, baselines);
    LOG.info(
        "verification of {}: {} documents, copy has {}, changed during the copy: {}",
        source,
        sourceCount,
        tmpCount,
        changed);
    return failsVerification(sourceCount, tmpCount, changed);
  }

  static boolean failsVerification(
      final long sourceCount, final long tmpCount, final boolean changed) {
    return changed || sourceCount != tmpCount;
  }

  private void setReplicas(final String index, final int replicas) throws IOException {
    put(
        index,
        "set the replicas of " + index,
        "index.number_of_replicas",
        String.valueOf(replicas));
  }

  private void put(final String index, final String operation, final String key, final String value)
      throws IOException {
    retrier.call(
        operation,
        () ->
            client
                .indices()
                .putSettings(p -> p.index(index).settings(s -> s.withJson(nested(key, value)))));
  }

  private static StringReader nested(final String key, final String value) {
    return new StringReader("{\"" + key + "\":\"" + value + "\"}");
  }

  private void awaitGreen(final String index) throws IOException {
    final var deadline = System.nanoTime() + GREEN_BUDGET.toNanos();
    while (true) {
      final var health =
          retrier.call(
              "wait for " + index,
              () ->
                  client
                      .cluster()
                      .health(
                          h ->
                              h.index(index)
                                  .waitForStatus(HealthStatus.Green)
                                  .timeout(Time.of(t -> t.time(WAIT_SLICE)))));
      if (!health.timedOut()) {
        return;
      }
      throttledLog.info("{} is not green yet", index);
      if (System.nanoTime() - deadline > 0) {
        throw new IllegalStateException(index + " is not green after " + GREEN_BUDGET);
      }
    }
  }

  private void writeMarker(
      final String tmp,
      final Map<String, JsonData> sourceMeta,
      final Map<String, Long> baselines,
      final Progress progress,
      final Map<String, Object> recorded)
      throws IOException {
    final var meta = new HashMap<>(sourceMeta);
    final var marker = new HashMap<String, Object>();
    marker.put(TmpCopy.Marker.SOURCE_NAME, tmp.substring(PreflightChecks.TMP_PREFIX.length()));
    marker.put(TmpCopy.Marker.BASELINES, baselines);
    marker.put(TmpCopy.Marker.COPY_COMPLETE, progress != Progress.CREATED);
    marker.put(TmpCopy.Marker.SWAP_STARTED, progress == Progress.SWAP_STARTED);
    marker.putAll(recorded);
    meta.put(TmpCopy.Marker.KEY, JsonData.of(marker, MAPPER));
    writeMeta(tmp, meta);
  }

  /** {@code _meta} is replaced as a whole, so the caller passes every entry that must stay. */
  private void writeMeta(final String index, final Map<String, JsonData> meta) throws IOException {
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

  private void clone(final String tmp, final Original original) throws IOException {
    final var settings = new HashMap<String, JsonData>();
    // a clone does not inherit the replicas of its source and would get the default
    settings.put("index.number_of_replicas", JsonData.of(original.replicas()));
    // the clone copies the temp copy's write block; the source gets back the blocks it had before
    settings.put("index.blocks.write", JsonData.of(false));
    original.settings.forEach(
        (key, value) -> {
          if (key.startsWith("index.blocks.") || key.startsWith("index.lifecycle.")) {
            settings.put(key, JsonData.of(value));
          }
        });
    settings.putIfAbsent("index.lifecycle.origination_date", JsonData.of(original.creationDate));
    retrier.call(
        "clone " + tmp,
        () ->
            client
                .indices()
                .clone(
                    c ->
                        c.index(tmp)
                            .target(original.name)
                            .settings(settings)
                            .aliases(original.aliases())));
  }

  /** What the source looked like before the copy, which the clone must give back. */
  static final class Original {
    private final String name;
    private final IndexState state;
    private final ObjectNode settingsTree;
    private final Map<String, String> settings = new HashMap<>();
    private final Map<String, JsonData> meta;
    private final String creationDate;

    Original(final String name, final IndexState state) {
      this.name = name;
      this.state = state;
      final var indexSettings = Objects.requireNonNull(state.settings(), "settings of " + name);
      final var index = Objects.requireNonNull(indexSettings.index(), "index settings of " + name);
      try {
        settingsTree = (ObjectNode) JSON.readTree(JsonpUtils.toJsonString(index, MAPPER));
      } catch (final IOException e) {
        throw new IllegalStateException("cannot read the settings of " + name, e);
      }
      flatten("index", settingsTree);
      creationDate =
          Objects.requireNonNull(settings.get("index.creation_date"), "creation date of " + name);
      meta = Objects.requireNonNull(state.mappings(), "mappings of " + name).meta();
    }

    private void flatten(final String prefix, final ObjectNode node) {
      node.properties()
          .forEach(
              e -> {
                final var key = prefix + "." + e.getKey();
                if (e.getValue() instanceof final ObjectNode child) {
                  flatten(key, child);
                } else {
                  settings.put(
                      key,
                      e.getValue().isValueNode() ? e.getValue().asText() : e.getValue().toString());
                }
              });
    }

    /**
     * What a run that finds only the temporary copy needs to give the source back its blocks,
     * aliases and ILM settings: the marker is all that is left of them once the source is deleted.
     */
    Map<String, Object> recorded(final long docCount) {
      final var aliasNodes = new HashMap<String, Object>();
      state
          .aliases()
          .forEach(
              (alias, definition) -> {
                try {
                  aliasNodes.put(alias, JSON.readTree(JsonpUtils.toJsonString(definition, MAPPER)));
                } catch (final IOException e) {
                  throw new IllegalStateException("cannot read the alias " + alias, e);
                }
              });
      final var recorded = new HashMap<String, Object>();
      recorded.put(TmpCopy.Marker.DOC_COUNT, docCount);
      recorded.put(TmpCopy.Marker.ALIASES, aliasNodes);
      recorded.put(TmpCopy.Marker.BLOCKS, withPrefix("index.blocks."));
      final var lifecycle = withPrefix("index.lifecycle.");
      lifecycle.putIfAbsent("index.lifecycle.origination_date", creationDate);
      recorded.put(TmpCopy.Marker.LIFECYCLE, lifecycle);
      return recorded;
    }

    private Map<String, String> withPrefix(final String prefix) {
      final var matching = new HashMap<String, String>();
      settings.forEach(
          (key, value) -> {
            if (key.startsWith(prefix)) {
              matching.put(key, value);
            }
          });
      return matching;
    }

    int replicas() {
      return Integer.parseInt(settings.get("index.number_of_replicas"));
    }

    /**
     * The source's settings as the body of the temporary copy's creation: no replicas and nothing
     * ES derives.
     */
    String settingsForTmp() {
      final var copy = settingsTree.deepCopy();
      NOT_COPIED_TO_TMP.forEach(copy::remove);
      copy.put("number_of_replicas", "0");
      return copy.toString();
    }

    TypeMapping mappings() {
      return Objects.requireNonNull(state.mappings());
    }

    Map<String, Alias> aliases() {
      return state.aliases();
    }
  }

  /** How far the copy has got, as the temporary copy's marker says. */
  private enum Progress {
    CREATED,
    COPY_COMPLETE,
    SWAP_STARTED
  }
}
