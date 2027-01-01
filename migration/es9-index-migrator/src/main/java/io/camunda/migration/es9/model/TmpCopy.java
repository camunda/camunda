/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.model;

import java.util.HashMap;
import java.util.Map;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * A temporary copy {@code es9-migration-tmp-<source>} that an earlier run left, with what its
 * marker says and what the source index looks like now.
 */
@NullMarked
public record TmpCopy(String tmpName, Marker marker, Source source) {

  /** Every temporary copy is named by this prefix and the name of its source index. */
  public static final String TMP_PREFIX = "es9-migration-tmp-";

  public static String tmpName(final String sourceName) {
    return TMP_PREFIX + sourceName;
  }

  public static String sourceName(final String tmpName) {
    return tmpName.substring(TMP_PREFIX.length());
  }

  /**
   * The {@code es9_migration} entry in the copy's mapping {@code _meta}.
   *
   * @param baselines {@code max_seq_no} of every primary shard of the source, by shard number, read
   *     before the copy
   * @param copyComplete the copy held every document of the source when it was verified against the
   *     baselines, and has its replicas; the source may have changed since
   * @param swapStarted the Job has begun to replace the source with a clone of the copy
   * @param cloneSpec what the clone needs from the source once it is deleted; null before the copy
   *     is complete
   */
  public record Marker(
      String sourceName,
      Map<String, Long> baselines,
      boolean copyComplete,
      boolean swapStarted,
      @Nullable CloneSpec cloneSpec) {
    /** The key in {@code _meta}, and the keys of its entries. */
    public static final String KEY = "es9_migration";

    public static final String SOURCE_NAME = "source_name";
    public static final String BASELINES = "baselines";
    public static final String COPY_COMPLETE = "copy_complete";
    public static final String DOC_COUNT = "doc_count";
    public static final String ALIASES = "aliases";
    public static final String BLOCKS = "blocks";
    public static final String LIFECYCLE = "lifecycle";
    public static final String SWAP_STARTED = "swap_started";

    public Marker(
        final String sourceName,
        final Map<String, Long> baselines,
        final boolean copyComplete,
        final boolean swapStarted) {
      this(sourceName, baselines, copyComplete, swapStarted, null);
    }

    /** The marker of a copy that has just been created, before any document is in it. */
    public static Marker created(final String sourceName, final Map<String, Long> baselines) {
      return new Marker(sourceName, baselines, false, false);
    }

    /** The marker once the copy holds every document and has its replicas. */
    public Marker withCopyComplete(final CloneSpec cloneSpec) {
      return new Marker(sourceName, baselines, true, false, cloneSpec);
    }

    /** The marker once the swap has begun, which is the last step before the source is deleted. */
    public Marker withSwapStarted() {
      return new Marker(sourceName, baselines, true, true, cloneSpec);
    }

    /**
     * The marker as it is read back from {@code _meta}. A marker without the source's name or the
     * baselines is not ours, and neither is a malformed one, so that the caller reports it instead
     * of crashing..
     */
    public static @Nullable Marker parse(final Map<?, ?> markerMap) {
      final var name = markerMap.get(SOURCE_NAME);
      final var baselines = markerMap.get(BASELINES);
      if (!(name instanceof final String sourceName)
          || !(baselines instanceof final Map<?, ?> shards)) {
        return null;
      }
      final var parsed = new HashMap<String, Long>();
      for (final var shard : shards.entrySet()) {
        if (!(shard.getValue() instanceof final Number seqNo)) {
          return null;
        }
        parsed.put(String.valueOf(shard.getKey()), seqNo.longValue());
      }
      return new Marker(
          sourceName,
          parsed,
          Boolean.TRUE.equals(markerMap.get(COPY_COMPLETE)),
          Boolean.TRUE.equals(markerMap.get(SWAP_STARTED)),
          parseCloneSpec(markerMap));
    }

    /** The map that {@link #parse} reads back, to be written to {@code _meta}. */
    public Map<String, Object> toMap() {
      final var map = new HashMap<String, Object>();
      map.put(SOURCE_NAME, sourceName);
      map.put(BASELINES, baselines);
      map.put(COPY_COMPLETE, copyComplete);
      map.put(SWAP_STARTED, swapStarted);
      if (cloneSpec != null) {
        map.put(DOC_COUNT, cloneSpec.docCount());
        map.put(ALIASES, cloneSpec.aliases());
        map.put(BLOCKS, cloneSpec.blocks());
        map.put(LIFECYCLE, cloneSpec.lifecycle());
      }
      return map;
    }

    private static @Nullable CloneSpec parseCloneSpec(final Map<?, ?> markerMap) {
      final var docCount = markerMap.get(DOC_COUNT);
      final var aliases = stringKeyed(markerMap.get(ALIASES));
      final var blocks = stringKeyed(markerMap.get(BLOCKS));
      final var lifecycle = stringKeyed(markerMap.get(LIFECYCLE));
      if (!(docCount instanceof final Number count)
          || aliases == null
          || blocks == null
          || lifecycle == null) {
        return null;
      }
      final var blockSettings = new HashMap<String, String>();
      blocks.forEach((key, value) -> blockSettings.put(key, String.valueOf(value)));
      final var lifecycleSettings = new HashMap<String, String>();
      lifecycle.forEach((key, value) -> lifecycleSettings.put(key, String.valueOf(value)));
      return new CloneSpec(count.longValue(), aliases, blockSettings, lifecycleSettings);
    }

    private static @Nullable Map<String, Object> stringKeyed(final @Nullable Object value) {
      if (!(value instanceof final Map<?, ?> map)) {
        return null;
      }
      final var copy = new HashMap<String, Object>();
      map.forEach((key, entry) -> copy.put(String.valueOf(key), entry));
      return copy;
    }
  }

  /**
   * What the clone of the copy needs from the source once the source is deleted: its aliases as
   * JSON, and the settings with the prefixes {@code index.blocks.} and {@code index.lifecycle.}.
   * The doc count is the one of the copy when it was verified, kept in the marker for whoever reads
   * it, and recovery does not compare it with anything.
   */
  public record CloneSpec(
      long docCount,
      Map<String, Object> aliases,
      Map<String, String> blocks,
      Map<String, String> lifecycle) {}

  /**
   * What exists now under the source's name.
   *
   * @param cloneOfTheCopy the index is the clone of the temporary copy: its own marker names it, or
   *     its settings say that it was cloned from the copy
   */
  public record Source(
      boolean exists,
      boolean pre8,
      boolean nonEmpty,
      boolean cloneOfTheCopy,
      boolean changedSinceBaselines) {

    /** Every flag is false until it is set, which is what a missing index looks like. */
    public static Builder builder() {
      return new Builder();
    }

    public static Source missing() {
      return builder().build();
    }

    /** A closed or red index cannot be counted or compared, so it counts as full and changed. */
    public static Source unreadable(final boolean pre8, final boolean cloneOfTheCopy) {
      return builder()
          .exists(true)
          .pre8(pre8)
          .nonEmpty(true)
          .cloneOfTheCopy(cloneOfTheCopy)
          .changedSinceBaselines(true)
          .build();
    }

    /** Names each flag of a {@link Source} where it is set, as five booleans in a row do not. */
    public static final class Builder {
      private boolean exists;
      private boolean pre8;
      private boolean nonEmpty;
      private boolean cloneOfTheCopy;
      private boolean changedSinceBaselines;

      public Builder exists(final boolean exists) {
        this.exists = exists;
        return this;
      }

      public Builder pre8(final boolean pre8) {
        this.pre8 = pre8;
        return this;
      }

      public Builder nonEmpty(final boolean nonEmpty) {
        this.nonEmpty = nonEmpty;
        return this;
      }

      public Builder cloneOfTheCopy(final boolean cloneOfTheCopy) {
        this.cloneOfTheCopy = cloneOfTheCopy;
        return this;
      }

      public Builder changedSinceBaselines(final boolean changedSinceBaselines) {
        this.changedSinceBaselines = changedSinceBaselines;
        return this;
      }

      public Source build() {
        return new Source(exists, pre8, nonEmpty, cloneOfTheCopy, changedSinceBaselines);
      }
    }
  }
}
