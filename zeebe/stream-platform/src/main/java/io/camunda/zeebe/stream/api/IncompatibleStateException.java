/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.api;

import io.camunda.zeebe.protocol.impl.record.VersionInfo;
import java.util.Optional;
import org.jspecify.annotations.Nullable;

/**
 * Thrown by a {@link RecordProcessor} from {@link RecordProcessor#init} or {@link
 * RecordProcessor#replay} when this broker cannot run the partition's state. The stream platform
 * reports the reason in its log and health report, and passes the minimum version to its owner
 * without reading it.
 */
public final class IncompatibleStateException extends RuntimeException {

  private final @Nullable VersionInfo minimumVersion;

  /**
   * @param reason explains the incompatibility to the operator
   * @param minimumVersion the inclusive lower bound on the broker version of a replica to hand
   *     leadership over to, or {@code null} when no safe lower bound is known
   */
  public IncompatibleStateException(
      final String reason, final @Nullable VersionInfo minimumVersion) {
    super(reason);
    this.minimumVersion = minimumVersion;
  }

  public Optional<VersionInfo> minimumVersion() {
    return Optional.ofNullable(minimumVersion);
  }
}
