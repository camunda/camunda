/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.backup.common.BackupStorePaths;
import io.camunda.zeebe.backup.gcs.GcsBackupStoreException.ConfigurationException;
import io.camunda.zeebe.backup.gcs.GcsConnectionConfig.Authentication.Auto;
import io.camunda.zeebe.backup.gcs.GcsConnectionConfig.Authentication.None;
import java.time.Duration;
import java.util.Optional;

public record GcsBackupConfig(
    String bucketName,
    String basePath,
    GcsConnectionConfig connection,
    int maxConcurrentTransfers,
    int bufferSize,
    Optional<Duration> readTimeout,
    Optional<Duration> writeTimeout,
    Retry retry) {
  public GcsBackupConfig(
      final String bucketName,
      final String basePath,
      final GcsConnectionConfig connection,
      final int maxConcurrentTransfers,
      final int bufferSize,
      final Optional<Duration> readTimeout,
      final Optional<Duration> writeTimeout,
      final Retry retry) {
    this.bucketName = requireBucketName(bucketName);
    this.basePath = sanitizeBasePath(basePath);
    this.connection = requireNonNull(connection);
    this.maxConcurrentTransfers = maxConcurrentTransfers;
    if (bufferSize <= 0) {
      throw new ConfigurationException("Expected bufferSize to be > 0, but got " + bufferSize);
    }
    this.bufferSize = bufferSize;
    this.readTimeout = readTimeout;
    this.writeTimeout = writeTimeout;
    this.retry = requireNonNull(retry);
  }

  private static String requireBucketName(final String bucketName) {
    if (bucketName == null || bucketName.isBlank()) {
      throw new ConfigurationException("bucketName must be provided");
    }
    return bucketName;
  }

  private static String sanitizeBasePath(final String basePath) {
    try {
      return BackupStorePaths.sanitizeBasePath(basePath).orElse(null);
    } catch (final IllegalArgumentException e) {
      throw new ConfigurationException(e.getMessage(), e);
    }
  }

  /**
   * Optional limits on how the client retries failing requests. Empty values leave the library
   * defaults in place.
   */
  public record Retry(Optional<Duration> totalTimeout, Optional<Integer> maxAttempts) {
    public Retry {
      // gax treats 0 as "no limit on attempts", which would silently not bound the retries
      maxAttempts.ifPresent(
          attempts -> {
            if (attempts <= 0) {
              throw new ConfigurationException(
                  "Expected retry maxAttempts to be > 0, but got " + attempts);
            }
          });
    }
  }

  public static final class Builder {
    private String bucketName;
    private String basePath;
    private String host;
    private GcsConnectionConfig.Authentication auth;
    private Duration readTimeout;
    private Duration writeTimeout;
    private Optional<Duration> retryTotalTimeout = Optional.empty();
    private Optional<Integer> retryMaxAttempts = Optional.empty();
    // 2MiB matches the default used by the GCS library's Path-based upload
    private int bufferSize = 2 * 1024 * 1024;

    /** Default parallelism for file transfers (uploads and downloads) using virtual threads */
    private int maxConcurrentTransfers = 50;

    public Builder withBucketName(final String bucketName) {
      this.bucketName = bucketName;
      return this;
    }

    public Builder withBasePath(final String basePath) {
      this.basePath = basePath;
      return this;
    }

    public Builder withHost(final String host) {
      this.host = host;
      return this;
    }

    /**
     * Maximum number of concurrent file transfers (uploads and downloads). The broker creates one
     * store per physical tenant, so this limit is shared by all partitions of the tenant.
     */
    public Builder withMaxConcurrentTransfers(final int maxConcurrentTransfers) {
      this.maxConcurrentTransfers = maxConcurrentTransfers;
      return this;
    }

    public Builder withoutAuthentication() {
      // This is only used for testing, so we can make up a project id for it.
      auth = new None("tmp");
      return this;
    }

    public Builder withAutoAuthentication() {
      auth = new Auto();
      return this;
    }

    public Builder withBufferSize(final int bufferSize) {
      this.bufferSize = bufferSize;
      return this;
    }

    public Builder withReadTimeout(final Duration readTimeout) {
      this.readTimeout = readTimeout;
      return this;
    }

    public Builder withWriteTimeout(final Duration writeTimeout) {
      this.writeTimeout = writeTimeout;
      return this;
    }

    public Builder withRetryTotalTimeout(final Optional<Duration> retryTotalTimeout) {
      this.retryTotalTimeout = retryTotalTimeout;
      return this;
    }

    public Builder withRetryMaxAttempts(final Optional<Integer> retryMaxAttempts) {
      this.retryMaxAttempts = retryMaxAttempts;
      return this;
    }

    public GcsBackupConfig build() {
      return new GcsBackupConfig(
          bucketName,
          basePath,
          new GcsConnectionConfig(host, auth),
          maxConcurrentTransfers,
          bufferSize,
          Optional.ofNullable(readTimeout),
          Optional.ofNullable(writeTimeout),
          new Retry(retryTotalTimeout, retryMaxAttempts));
    }
  }
}
