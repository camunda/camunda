/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import java.util.Map;
import org.jspecify.annotations.NullMarked;

/**
 * A temporary copy {@code es9-migration-tmp-<source>} that an earlier run left, with what its
 * marker says and what the source index looks like now.
 */
@NullMarked
record TmpCopy(String tmpName, Marker marker, Source source) {

  /**
   * The {@code es9_migration} entry in the copy's mapping {@code _meta}.
   *
   * @param baselines {@code max_seq_no} of every primary shard of the source, by shard number, read
   *     before the copy
   * @param swapStarted the Job has begun to replace the source with a clone of the copy
   */
  record Marker(String sourceName, Map<String, Long> baselines, boolean swapStarted) {
    /** The key in {@code _meta}, and the keys of its entries. */
    static final String KEY = "es9_migration";

    static final String SOURCE_NAME = "source_name";
    static final String BASELINES = "baselines";
    static final String SWAP_STARTED = "swap_started";
  }

  /** What exists now under the source's name. */
  record Source(
      boolean exists,
      boolean pre8,
      boolean nonEmpty,
      boolean carriesMarker,
      boolean changedSinceBaselines) {}
}
