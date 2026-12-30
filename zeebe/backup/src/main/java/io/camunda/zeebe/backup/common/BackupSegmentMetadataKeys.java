/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

/**
 * Keys for optional {@code .seg} metadata written by the broker. Each key identifies its layout.
 */
public final class BackupSegmentMetadataKeys {

  /**
   * First index uploaded after a log-compaction gap, or a later index bounding it, as 8 big-endian
   * bytes. Store-tail recovery uses this bound to tell whether a newer confirmed backup checkpoint
   * supersedes the gap.
   */
  public static final int NON_CONTIGUOUS = 0x7001;

  /**
   * Index of counted, timestamped {@code CHECKPOINT.CREATED} marker events in the segment: total
   * count and up to 256 representative entries. When all markers are present (including zero),
   * readers answer from metadata alone; otherwise they scan the segment body.
   */
  public static final int MARKER_INDEX = 0x7002;

  private BackupSegmentMetadataKeys() {}
}
