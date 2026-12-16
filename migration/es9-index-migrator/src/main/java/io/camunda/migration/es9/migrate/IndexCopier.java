/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.migrate;

import co.elastic.clients.elasticsearch._types.mapping.TypeMapping;
import co.elastic.clients.elasticsearch.indices.Alias;
import co.elastic.clients.elasticsearch.indices.IndexState;
import co.elastic.clients.json.JsonData;
import co.elastic.clients.json.JsonpUtils;
import co.elastic.clients.json.jackson.JacksonJsonpMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.camunda.migration.es9.classify.Resume;
import io.camunda.migration.es9.command.ReasonCode;
import io.camunda.migration.es9.es.ClusterInspector;
import io.camunda.migration.es9.es.Fence;
import io.camunda.migration.es9.es.IndexDeleter;
import io.camunda.migration.es9.es.IndexOperations;
import io.camunda.migration.es9.model.TmpCopy;
import java.io.IOException;
import java.io.StringReader;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Rewrites one pre-8 index through a temporary copy, so that the index ends ES 8-created under the
 * same name. A clone keeps the creation version of its source, so the source is cloned from the
 * temporary copy, which this class creates on ES 8.
 */
@NullMarked
public final class IndexCopier {

  /** The steps that delete the source or clone over where it was. */
  private static final Set<Resume.Step> STEPS_DELETING_THE_SOURCE =
      EnumSet.of(
          Resume.Step.CONTINUE_AFTER_COPY,
          Resume.Step.SWAP_IF_UNCHANGED,
          Resume.Step.ROLL_FORWARD,
          Resume.Step.DELETE_SOURCE_THEN_ROLL_FORWARD);

  private static final Logger LOG = LoggerFactory.getLogger(IndexCopier.class);
  private static final ObjectMapper JSON = new ObjectMapper();
  private static final JacksonJsonpMapper MAPPER = new JacksonJsonpMapper();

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

  private final IndexOperations ops;
  private final ClusterInspector inspector;
  private final IndexDeleter deleter;
  private final Fence fence;

  public IndexCopier(
      final IndexOperations ops,
      final ClusterInspector inspector,
      final IndexDeleter deleter,
      final Fence fence) {
    this.ops = ops;
    this.inspector = inspector;
    this.deleter = deleter;
    this.fence = fence;
  }

  /**
   * Copies the index, redoing it once per Job when the verification fails. The redo is counted in
   * the state document, so a retried pod of the same Job does not get another one. Every pod makes
   * one full copy before it looks at the count, so a Job that keeps crashing can make more than two
   * copies of an index.
   *
   * @return whether the index was rewritten; when false the index is untouched and no temporary
   *     copy is left
   */
  boolean copy(final String source) throws IOException {
    var copyWasGreen = false;
    while (true) {
      final var state = inspector.copyState(source);
      final var resume = Resume.of(state.marker(), state.copyExists(), state.source());
      LOG.info("{}: {}", source, resume);
      if (STEPS_DELETING_THE_SOURCE.contains(resume.step()) && !copyWasGreen) {
        // the copy is all that is left once the source is gone, so it must not be a single copy.
        // A resumed copy can wait hours for its replicas, and the source could potentially change
        // meanwhile, so the state is read again after the wait, before anything is deleted
        ops.awaitGreen(TmpCopy.tmpName(source));
        copyWasGreen = true;
        continue;
      }
      switch (resume.step()) {
        case START -> {
          return withRedo(source, () -> copyOnce(source));
        }
        case CONTINUE_REINDEX -> {
          final var marker = Objects.requireNonNull(state.marker());
          return withRedo(source, () -> continueReindex(source, marker));
        }
        case CONTINUE_AFTER_COPY -> {
          final var marker = Objects.requireNonNull(state.marker());
          if (marker.recorded() == null) {
            // the source is still there, so copying it again loses nothing
            LOG.warn(
                "the marker of the copy of {} lacks what the clone needs, deleting it", source);
            deleter.deleteIndex(TmpCopy.tmpName(source));
            continue;
          }
          return withRedo(source, () -> continueAfterCopy(source, marker));
        }
        case SWAP_IF_UNCHANGED -> {
          return swapIfUnchanged(source, Objects.requireNonNull(state.marker()));
        }
        case ROLL_FORWARD, DELETE_SOURCE_THEN_ROLL_FORWARD -> {
          return rollForward(source, Objects.requireNonNull(state.marker()));
        }
        case FINISH_CLONE -> {
          LOG.info("finishing the clone of {}", source);
          finishClone(source, TmpCopy.tmpName(source));
          return true;
        }
        case DONE -> {
          return true;
        }
        case STRIP_MARKER -> {
          stripMarker(source);
          return true;
        }
        case DELETE_COPY -> deleter.deleteIndex(TmpCopy.tmpName(source));
        case HOLD -> {
          if (!inspector.isRed(source)) {
            throw hold(source, Objects.requireNonNull(resume.holdReason()));
          }
          // a source that is red after a node restart is not evidence of a write or of a new
          // index, and a HOLD outlives the Job: wait for it, then decide again
          LOG.warn("{} is red, waiting for it before deciding that a human has to look", source);
          ops.awaitGreen(source);
          // the copy may have lost a replica in the same outage, and it must be green again
          // before the source can go
          copyWasGreen = false;
        }
        default -> throw new IllegalStateException("unhandled: " + resume);
      }
    }
  }

  private HoldException hold(final String source, final ReasonCode code) throws IOException {
    final var reason = code.with(Resume.holdDetail(code, source, TmpCopy.tmpName(source)));
    LOG.error("holding, a human has to resolve {}", reason);
    fence.write(doc -> doc.withHold(reason));
    return new HoldException(reason);
  }

  /** The clone is done and its copy is gone: only the marker the clone inherited is left. */
  private void stripMarker(final String source) throws IOException {
    ops.writeMeta(source, withoutMarker(new Original(source, ops.read(source)).meta), fence::check);
    LOG.info("removed the marker of {}", source);
  }

  private boolean withRedo(final String source, final Attempt first) throws IOException {
    if (first.run()) {
      return true;
    }
    if (fence.state().redo().getOrDefault(source, 0) > 0) {
      LOG.warn("the copy of {} did not verify and this Job has redone it already", source);
      return false;
    }
    LOG.warn("the copy of {} did not verify, redoing it once", source);
    fence.write(doc -> doc.withRedoOf(source));
    return copyOnce(source);
  }

  private boolean copyOnce(final String source) throws IOException {
    final var tmp = TmpCopy.tmpName(source);
    final var state = ops.read(source);
    final var original = new Original(source, state);

    LOG.info("copying {} through {}", source, tmp);
    final var baselines = inspector.seqNoBaselines(source);
    // the marker is part of the creation, so that no temporary copy exists without it
    ops.create(
        tmp,
        original.settingsForTmp(),
        withMeta(
            original.mappings(), marked(tmp, original.meta, baselines, Progress.CREATED, null)));
    LOG.info("created {} without replicas", tmp);
    // the baselines count unrefreshed writes, which the reindex cannot read
    ops.refresh(source);
    ops.reindex(source, tmp, fence::check);
    return afterReindex(source, original, baselines);
  }

  /**
   * Continues after a pod died during the reindex: the task it started keeps running in
   * Elasticsearch and is waited for, and when none runs the documents that the copy lacks are
   * reindexed into it.
   */
  private boolean continueReindex(final String source, final TmpCopy.Marker marker)
      throws IOException {
    LOG.info("continuing the copy of {} at the reindex", source);
    final var original = new Original(source, ops.read(source));
    // the baselines count unrefreshed writes, which the reindex cannot read
    ops.refresh(source);
    resumeReindex(source, TmpCopy.tmpName(source), marker.baselines());
    return afterReindex(source, original, marker.baselines());
  }

  /** Continues after a pod died once the copy was complete, before the swap began. */
  private boolean continueAfterCopy(final String source, final TmpCopy.Marker marker)
      throws IOException {
    LOG.info("continuing the copy of {} at the write block", source);
    final var tmp = TmpCopy.tmpName(source);
    final var copy = new Original(tmp, ops.read(tmp));
    return blockAndSwap(
        source,
        tmp,
        withoutMarker(copy.meta),
        marker.baselines(),
        copy.replicas(),
        Objects.requireNonNull(marker.recorded()));
  }

  /**
   * Continues after a pod died during the swap while the source was still there. The source is
   * deleted only if it is what the copy was made of: unchanged since the baselines, with as many
   * documents. Otherwise it took writes that the copy lacks, and a human decides.
   */
  private boolean swapIfUnchanged(final String source, final TmpCopy.Marker marker)
      throws IOException {
    final var tmp = TmpCopy.tmpName(source);
    final var recorded = recordedOrHold(source, marker);
    if (verificationFailed(source, tmp, marker.baselines())) {
      throw hold(source, ReasonCode.SWAP_CONFLICT);
    }
    LOG.info("continuing the swap of {}, it is what {} was made of", source, tmp);
    swap(source, tmp, replicasOf(tmp), recorded);
    return true;
  }

  /** A marker without what the clone needs cannot be rolled on, so a human has to look. */
  private TmpCopy.Recorded recordedOrHold(final String source, final TmpCopy.Marker marker)
      throws IOException {
    final var recorded = marker.recorded();
    if (recorded == null) {
      throw hold(source, ReasonCode.UNRECOVERABLE_SWAP);
    }
    return recorded;
  }

  private int replicasOf(final String index) throws IOException {
    return new Original(index, ops.read(index)).replicas();
  }

  private static Map<String, JsonData> withoutMarker(final Map<String, JsonData> meta) {
    final var copy = new HashMap<>(meta);
    copy.remove(TmpCopy.Marker.KEY);
    return copy;
  }

  /** From a finished reindex: verifies the copy, gives it its replicas and swaps it in. */
  private boolean afterReindex(
      final String source, final Original original, final Map<String, Long> baselines)
      throws IOException {
    final var tmp = TmpCopy.tmpName(source);
    if (verificationFailed(source, tmp, baselines)) {
      LOG.warn("deleting {}, the copy of {} did not verify after the reindex", tmp, source);
      deleter.deleteIndex(tmp);
      return false;
    }

    ops.putSetting(tmp, "index.number_of_replicas", String.valueOf(original.replicas()));
    LOG.info("waiting for {} to be green with {} replicas", tmp, original.replicas());
    ops.awaitGreen(tmp);

    final var recorded = original.recorded(inspector.exactDocCount(tmp));
    writeMarker(tmp, original.meta, baselines, Progress.COPY_COMPLETE, recorded);
    return blockAndSwap(source, tmp, original.meta, baselines, original.replicas(), recorded);
  }

  /**
   * From a complete copy: write-blocks it, checks it against the source once more, and replaces the
   * source with a clone of it.
   *
   * @return false when the copy did not verify and was deleted
   */
  private boolean blockAndSwap(
      final String source,
      final String tmp,
      final Map<String, JsonData> sourceMeta,
      final Map<String, Long> baselines,
      final int replicas,
      final TmpCopy.Recorded recorded)
      throws IOException {
    ops.putSetting(tmp, "index.blocks.write", "true");
    LOG.info("write-blocked {}, verifying it against {} again", tmp, source);
    // the source kept taking writes while the copy waited for its replicas, and the copy is all
    // that is left once the source is gone
    if (verificationFailed(source, tmp, baselines)) {
      LOG.warn("deleting {}, {} changed while the copy waited for its replicas", tmp, source);
      deleter.deleteIndex(tmp);
      return false;
    }
    writeMarker(tmp, sourceMeta, baselines, Progress.SWAP_STARTED, recorded);
    swap(source, tmp, replicas, recorded);
    return true;
  }

  /** Replaces the source with a clone of the copy and removes the copy and its marker. */
  private void swap(
      final String source, final String tmp, final int replicas, final TmpCopy.Recorded recorded)
      throws IOException {
    LOG.info("deleting {}, {} holds all its documents", source, tmp);
    deleter.deleteIndex(source);

    LOG.info("cloning {} to {}", tmp, source);
    clone(tmp, source, replicas, recorded);
    LOG.info("cloned {} to {}", tmp, source);
    finishClone(source, tmp);
  }

  /** What follows the clone, each step safe to run again */
  private void finishClone(final String source, final String tmp) throws IOException {
    LOG.info("waiting for {} to be green", source);
    ops.awaitGreen(source);

    deleter.deleteIndex(tmp);
    LOG.info("deleted {}", tmp);

    stripMarker(source);
    LOG.info("rewrote {} as an ES 8 index", source);
  }

  /**
   * Continues after a pod died once the source was deleted, or replaced by a new empty index. The
   * copy is all that is left of the data, and the marker holds what the clone needs.
   */
  private boolean rollForward(final String source, final TmpCopy.Marker marker) throws IOException {
    final var recorded = recordedOrHold(source, marker);
    final var tmp = TmpCopy.tmpName(source);
    LOG.info("rolling the swap of {} forward from {}", source, tmp);
    // deleting a source that is gone is a no-op, and a new empty one has to go before the clone
    swap(source, tmp, replicasOf(tmp), recorded);
    return true;
  }

  private void resumeReindex(
      final String source, final String tmp, final Map<String, Long> baselines) throws IOException {
    final var runningTask = ops.findReindexTask(source);
    if (runningTask.isPresent()) {
      LOG.info(
          "the reindex of {} still runs as task {}, waiting for it", source, runningTask.get());
      ops.awaitReindex(runningTask.get(), source);
    } else if (needsReindexOfTheRest(
        inspector.exactDocCount(source),
        inspector.exactDocCount(tmp),
        inspector.changedSince(source, baselines))) {
      LOG.info("no reindex of {} runs and {} lacks documents, reindexing the rest", source, tmp);
      ops.reindexIntoPartial(source, tmp, fence::check);
    } else {
      // either the copy is full, or the source changed and the verification deletes the copy for
      // the redo
      LOG.info("no reindex of {} needed into {}", source, tmp);
    }
  }

  static boolean needsReindexOfTheRest(
      final long sourceCount, final long tmpCount, final boolean changed) {
    return !changed && tmpCount < sourceCount;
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
    return differsFromSource(sourceCount, tmpCount, changed);
  }

  static boolean differsFromSource(
      final long sourceCount, final long tmpCount, final boolean changed) {
    return changed || sourceCount != tmpCount;
  }

  private void writeMarker(
      final String tmp,
      final Map<String, JsonData> sourceMeta,
      final Map<String, Long> baselines,
      final Progress progress,
      final TmpCopy.Recorded recorded)
      throws IOException {
    // a pod that was superseded must not set the progress back behind the pod that took over
    ops.writeMeta(tmp, marked(tmp, sourceMeta, baselines, progress, recorded), fence::check);
  }

  private static Map<String, JsonData> marked(
      final String tmp,
      final Map<String, JsonData> sourceMeta,
      final Map<String, Long> baselines,
      final Progress progress,
      final TmpCopy.@Nullable Recorded recorded) {
    final var meta = new HashMap<>(sourceMeta);
    final var marker = new HashMap<String, Object>();
    marker.put(TmpCopy.Marker.SOURCE_NAME, TmpCopy.sourceName(tmp));
    marker.put(TmpCopy.Marker.BASELINES, baselines);
    marker.put(TmpCopy.Marker.COPY_COMPLETE, progress != Progress.CREATED);
    marker.put(TmpCopy.Marker.SWAP_STARTED, progress == Progress.SWAP_STARTED);
    if (recorded != null) {
      marker.put(TmpCopy.Marker.DOC_COUNT, recorded.docCount());
      marker.put(TmpCopy.Marker.ALIASES, recorded.aliases());
      marker.put(TmpCopy.Marker.BLOCKS, recorded.blocks());
      marker.put(TmpCopy.Marker.LIFECYCLE, recorded.lifecycle());
    }
    meta.put(TmpCopy.Marker.KEY, JsonData.of(marker, MAPPER));
    return meta;
  }

  /** The typed mapping has no way to change {@code _meta}, so it goes through its JSON. */
  private static TypeMapping withMeta(final TypeMapping mappings, final Map<String, JsonData> meta)
      throws IOException {
    final var body = (ObjectNode) JSON.readTree(JsonpUtils.toJsonString(mappings, MAPPER));
    final var entries = body.putObject("_meta");
    for (final var entry : meta.entrySet()) {
      entries.set(entry.getKey(), JSON.readTree(entry.getValue().toJson().toString()));
    }
    return TypeMapping.of(m -> m.withJson(new StringReader(body.toString())));
  }

  /**
   * Clones the copy to the source's name, from what the marker recorded, so that it also works when
   * the source is gone.
   */
  private void clone(
      final String tmp, final String source, final int replicas, final TmpCopy.Recorded recorded)
      throws IOException {
    final var settings = new HashMap<String, JsonData>();
    // a clone does not inherit the replicas of its source and would get the default
    settings.put("index.number_of_replicas", JsonData.of(replicas));
    // the clone copies the temp copy's write block; the source gets back the blocks it had before
    settings.put("index.blocks.write", JsonData.of(false));
    recorded.blocks().forEach((key, value) -> settings.put(key, JsonData.of(value)));
    recorded.lifecycle().forEach((key, value) -> settings.put(key, JsonData.of(value)));
    final var aliases = new HashMap<String, Alias>();
    recorded.aliases().forEach((name, json) -> aliases.put(name, alias(json)));
    ops.clone(tmp, source, settings, aliases);
  }

  private static Alias alias(final Object json) {
    return JsonData.of(json, MAPPER).to(Alias.class, MAPPER);
  }

  /** What the source looked like before the copy, which the clone must give back. */
  static final class Original {
    private final IndexState state;
    private final ObjectNode settingsTree;
    private final Map<String, String> settings = new HashMap<>();
    private final Map<String, JsonData> meta;
    private final String creationDate;

    Original(final String name, final IndexState state) {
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
    TmpCopy.Recorded recorded(final long docCount) {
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
      final var lifecycle = withPrefix("index.lifecycle.");
      lifecycle.putIfAbsent("index.lifecycle.origination_date", creationDate);
      return new TmpCopy.Recorded(docCount, aliasNodes, withPrefix("index.blocks."), lifecycle);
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

  @FunctionalInterface
  private interface Attempt {
    boolean run() throws IOException;
  }

  /** How far the copy has got, as the temporary copy's marker says. */
  private enum Progress {
    CREATED,
    COPY_COMPLETE,
    SWAP_STARTED
  }
}
