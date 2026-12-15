/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.model;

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
   * @param recorded what the clone needs of the source once it is deleted; null before the copy is
   *     complete
   */
  public record Marker(
      String sourceName,
      Map<String, Long> baselines,
      boolean copyComplete,
      boolean swapStarted,
      @Nullable Recorded recorded) {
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
  }

  /**
   * What the source had that the copy does not keep: its aliases as JSON, and the settings with the
   * prefixes {@code index.blocks.} and {@code index.lifecycle.}.
   */
  public record Recorded(
      long docCount,
      Map<String, Object> aliases,
      Map<String, String> blocks,
      Map<String, String> lifecycle) {}

  /** What exists now under the source's name. */
  public record Source(
      boolean exists,
      boolean pre8,
      boolean nonEmpty,
      boolean carriesMarker,
      boolean changedSinceBaselines) {}
}
