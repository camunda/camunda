/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.model;

/**
 * A pre-8 index as {@code prepare} sees it.
 *
 * @param unreadable a primary shard is not allocated (health red), so it cannot be counted or
 *     copied
 * @param system ES reports it as a system index, or it backs a data stream; {@code migrate} handles
 *     it through the system features or the stream, not by copying it
 * @param docCount documents after a refresh; {@code _cat/indices} counts can be stale
 * @param aliased whether any alias points at the index
 * @param shards primary shard count
 */
public record IndexInfo(
    String name,
    boolean closed,
    boolean unreadable,
    boolean system,
    long docCount,
    boolean aliased,
    int shards,
    int replicas) {

  public boolean empty() {
    return docCount == 0;
  }

  /** Primary and replica shards, which the temporary copy of this index adds while it exists. */
  public int totalShards() {
    return shards * (1 + replicas);
  }
}
