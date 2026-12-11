/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.segment;

/**
 * Storage tier of a {@code .seg} object: {@link #BROKER} (L0 broker upload) or {@link #ROLLUP} (L1
 * compacted segment). Unknown unsigned-byte codes (0..255) are preserved for forward compatibility.
 */
public record BackupSegmentLevel(int code) {

  public static final BackupSegmentLevel BROKER = new BackupSegmentLevel(0);
  public static final BackupSegmentLevel ROLLUP = new BackupSegmentLevel(1);

  public BackupSegmentLevel {
    if (code < 0 || code > 0xFF) {
      throw new IllegalArgumentException("level must fit in an unsigned byte, but got " + code);
    }
  }

  public static BackupSegmentLevel of(final int code) {
    return switch (code) {
      case 0 -> BROKER;
      case 1 -> ROLLUP;
      default -> new BackupSegmentLevel(code);
    };
  }
}
