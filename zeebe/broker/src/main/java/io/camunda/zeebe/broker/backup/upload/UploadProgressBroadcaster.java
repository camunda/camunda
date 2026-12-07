/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import io.camunda.zeebe.backup.upload.UploadedPosition;

/** Broadcasts a partition leader's latest {@link UploadedPosition} to follower replicas. */
@FunctionalInterface
public interface UploadProgressBroadcaster {

  /** Sends {@code progress} to the other members of this partition. */
  void broadcast(UploadedPosition progress);

  /** Returns a no-op broadcaster used when log upload is disabled or on non-leader roles. */
  static UploadProgressBroadcaster noop() {
    return ignored -> {};
  }
}
