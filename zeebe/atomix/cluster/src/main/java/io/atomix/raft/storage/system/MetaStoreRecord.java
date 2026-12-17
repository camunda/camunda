/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.atomix.raft.storage.system;

import static com.google.common.base.Preconditions.checkArgument;

import io.atomix.raft.storage.serializer.MetaEncoder;

/**
 * Represents information stored in the MetaStore with "Meta" SBE message (see
 * raft-entry-schema.xml)
 */
public record MetaStoreRecord(
    long term, long lastFlushedIndex, long commitIndex, String votedFor, long incarnation) {

  /** The value of {@link #incarnation()} when the record does not have one. */
  public static final long NO_INCARNATION = MetaEncoder.incarnationNullValue();

  public MetaStoreRecord {
    checkArgument(term >= 0, "term must be >= 0, but was: %s", term);
    checkArgument(
        lastFlushedIndex >= -1,
        "lastFlushedIndex term must be >= -1, but was: %s",
        lastFlushedIndex);
    checkArgument(commitIndex >= -1, "commitIndex must be >= -1 , but was: %s", commitIndex);
  }
}
