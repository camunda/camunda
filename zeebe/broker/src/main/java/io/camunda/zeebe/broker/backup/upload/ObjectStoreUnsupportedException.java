/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

/**
 * The partition's backup store does not expose an {@link io.camunda.zeebe.backup.api.ObjectStore},
 * so continuous log uploads, snapshot uploads, and streaming backups cannot run against it. Unlike
 * a store outage, retrying never helps.
 */
public final class ObjectStoreUnsupportedException extends UnsupportedOperationException {

  public ObjectStoreUnsupportedException(
      final int partitionId, final UnsupportedOperationException cause) {
    super(
        "Backup store of partition "
            + partitionId
            + " does not expose an object store; streaming backups cannot use it",
        cause);
  }
}
