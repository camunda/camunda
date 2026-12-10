/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.management;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupDescriptor;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.snapshots.SnapshotReservation;
import java.util.Optional;
import java.util.OptionalLong;

interface InProgressBackup {

  OptionalLong getFirstLogPosition();

  BackupDescriptor backupDescriptor();

  BackupIdentifier id();

  ActorFuture<Void> reserveSnapshot();

  ActorFuture<Void> findSnapshotFiles();

  ActorFuture<Void> findSegmentFiles();

  Backup createBackup();

  /**
   * Reserves the snapshot of this backup again, independently of the reservations released by
   * {@link #close()} or when the backup service closes, so its files stay on disk while a store
   * reads them. Empty if the backup has no snapshot.
   */
  ActorFuture<Optional<SnapshotReservation>> reserveSnapshotFiles();

  void close();
}
