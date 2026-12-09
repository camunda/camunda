/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.api;

import java.util.List;

/**
 * A partition's checkpoints and backup ranges as committed by its stream processor. The {@code
 * revision} increases with every committed change, so of two snapshots the one with the higher
 * revision is the newer state.
 */
public record BackupMetadataSnapshot(
    long revision, List<Checkpoint> checkpoints, List<BackupRange> ranges) {

  public BackupMetadataSnapshot {
    checkpoints = List.copyOf(checkpoints);
    ranges = List.copyOf(ranges);
  }
}
