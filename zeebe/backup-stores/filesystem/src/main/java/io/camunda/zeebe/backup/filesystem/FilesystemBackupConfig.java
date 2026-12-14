/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import org.jspecify.annotations.Nullable;

public record FilesystemBackupConfig(@Nullable String basePath, int maxConcurrentTransfers) {
  public static final int DEFAULT_MAX_CONCURRENT_TRANSFERS = 8;

  public FilesystemBackupConfig(final @Nullable String basePath) {
    this(basePath, DEFAULT_MAX_CONCURRENT_TRANSFERS);
  }

  public static class Builder {

    private @Nullable String basePath;
    private int maxConcurrentTransfers = DEFAULT_MAX_CONCURRENT_TRANSFERS;

    /**
     * The base path to store all related backup files in.
     *
     * @param basePath the base path of all backups
     * @return the builder for chaining
     */
    public Builder withBasePath(final String basePath) {
      this.basePath = basePath;
      return this;
    }

    public Builder withMaxConcurrentTransfers(final int maxConcurrentTransfers) {
      this.maxConcurrentTransfers = maxConcurrentTransfers;
      return this;
    }

    public FilesystemBackupConfig build() {
      return new FilesystemBackupConfig(basePath, maxConcurrentTransfers);
    }
  }
}
