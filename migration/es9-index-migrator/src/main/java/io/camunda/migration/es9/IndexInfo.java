/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

/**
 * A pre-8 index as {@code prepare} sees it.
 *
 * @param docCount documents after a refresh; {@code _cat/indices} counts can be stale
 * @param aliased whether any alias points at the index
 * @param shards primary shard count
 */
record IndexInfo(
    String name, boolean closed, long docCount, boolean aliased, int shards, int replicas) {

  boolean empty() {
    return docCount == 0;
  }

  /** Primary and replica shards, which the temporary copy of this index adds while it exists. */
  int totalShards() {
    return shards * (1 + replicas);
  }
}
