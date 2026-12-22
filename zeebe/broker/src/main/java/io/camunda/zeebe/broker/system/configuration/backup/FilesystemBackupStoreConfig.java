/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.configuration.backup;

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupConfig;
import io.camunda.zeebe.backup.filesystem.FilesystemBackupStore;
import io.camunda.zeebe.broker.system.configuration.ConfigurationEntry;
import java.util.Objects;
import java.util.concurrent.Semaphore;

public class FilesystemBackupStoreConfig implements ConfigurationEntry {

  private String basePath;

  /** Maximum simultaneous file transfers shared by all partitions of this tenant on a broker. */
  private int maxConcurrentTransfers = FilesystemBackupConfig.DEFAULT_MAX_CONCURRENT_TRANSFERS;

  // Normal and recovery managers share this tenant configuration, even when their stores overlap.
  private transient Semaphore transferPermits = new Semaphore(maxConcurrentTransfers, true);

  BackupStore createStore() {
    return FilesystemBackupStore.of(toStoreConfig(this), transferPermits);
  }

  public int getMaxConcurrentTransfers() {
    return maxConcurrentTransfers;
  }

  public void setMaxConcurrentTransfers(final int maxConcurrentTransfers) {
    this.maxConcurrentTransfers = maxConcurrentTransfers;
    transferPermits = new Semaphore(maxConcurrentTransfers, true);
  }

  public String getBasePath() {
    return basePath;
  }

  public void setBasePath(final String basePath) {
    this.basePath = basePath;
  }

  public static FilesystemBackupConfig toStoreConfig(final FilesystemBackupStoreConfig config) {
    return new FilesystemBackupConfig.Builder()
        .withBasePath(config.getBasePath())
        .withMaxConcurrentTransfers(config.getMaxConcurrentTransfers())
        .build();
  }

  @Override
  public int hashCode() {
    return Objects.hash(basePath, maxConcurrentTransfers);
  }

  @Override
  public boolean equals(final Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final FilesystemBackupStoreConfig that = (FilesystemBackupStoreConfig) o;
    return maxConcurrentTransfers == that.maxConcurrentTransfers
        && Objects.equals(basePath, that.basePath);
  }

  @Override
  public String toString() {
    return "FilesystemBackupStoreConfig{"
        + "basePath='"
        + basePath
        + '\''
        + ", maxConcurrentTransfers="
        + maxConcurrentTransfers
        + '}';
  }
}
