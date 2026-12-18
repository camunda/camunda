/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

/**
 * Policy deciding whether newly taken backups use the streaming backup layout (continuous {@code
 * .seg} log objects, deduplicated snapshot archives, and manifest-only backup records) instead of
 * the legacy per-backup layout.
 */
@FunctionalInterface
public interface BackupFormatGate {

  /** Returns {@code true} if newly taken backups should use the streaming backup layout. */
  boolean useNewLayout();

  /**
   * Whether all replicas can replay checkpoint creation timestamps and v2 backup confirmations. The
   * streaming layout already requires 8.11; the legacy layout needs an explicit version check.
   */
  default boolean allReplicasSupport811Records() {
    return useNewLayout();
  }

  /** Returns a gate that always selects the streaming backup layout. */
  static BackupFormatGate alwaysNewLayout() {
    return () -> true;
  }

  /** Returns a gate that always selects the legacy backup layout. */
  static BackupFormatGate alwaysLegacy() {
    return () -> false;
  }
}
