/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.s3;

import io.camunda.zeebe.backup.common.BackupStorePaths;
import java.time.Duration;
import java.util.HashSet;
import java.util.Optional;
import org.apache.commons.compress.compressors.CompressorStreamFactory;
import org.jspecify.annotations.Nullable;

/**
 * Holds configuration for the {@link S3BackupStore S3 Backup Store}.
 *
 * <p>Streaming backups upload large files with multipart uploads. A broker that crashes abruptly
 * (for example {@code SIGKILL} or OOM) cannot abort them, and S3 keeps and bills their uploaded
 * parts until they are aborted, so configure an {@code AbortIncompleteMultipartUpload} lifecycle
 * rule on the bucket.
 *
 * @param bucketName Name of the bucket that will be used for storing backups.
 * @param endpoint URL for the S3 endpoint to connect to.
 * @param region Name of the S3 region to use, will be parsed by {@link
 *     software.amazon.awssdk.regions.Region#of(String)}. If no value is provided, the AWS SDK will
 *     try to discover an appropriate value from the environment.
 * @param credentials If no value is provided, the AWS SDK will try to discover appropriate values
 *     from the environment.
 * @param apiCallTimeout Used as the overall api call timeout for the AWS SDK. API calls that exceed
 *     the timeout may fail and result in failed backups.
 * @param forcePathStyleAccess Forces the AWS SDK to always use paths for accessing the bucket. Off
 *     by default, which allows the AWS SDK to choose virtual-hosted-style bucket access.
 * @param compressionAlgorithm Algorithm to use (if any) for compressing backup contents. Applies
 *     only to file-set backups; streaming backup objects under {@code streaming/} are stored
 *     verbatim, because their {@code .seg} files already consist of seekable zstd frames and ranged
 *     reads must see exact byte offsets.
 * @param basePath Prefix to use for all objects in this bucket. Leading and trailing '/' are
 *     removed, and a blank value means no prefix.
 * @param maxConcurrentConnections Maximum number of connections allowed in a connection pool. The
 *     broker creates one store per physical tenant, so this limit is shared by all partitions of
 *     the tenant.
 * @param connectionAcquisitionTimeout Timeout for acquiring an already-established connection from
 *     a connection pool to a remote service.
 * @param readTimeout Timeout for reading a response from an already-established connection. A
 *     single request exceeding this timeout fails and may be retried, as long as {@code
 *     apiCallTimeout} is not exhausted. If empty, the AWS SDK default of 30s is used.
 * @param writeTimeout Timeout for writing a request to an already-established connection, with the
 *     same retry semantics as {@code readTimeout}. If empty, the AWS SDK default of 30s is used.
 * @param ssecKey Optional base64-encoded 32-byte AES-256 key. When present, all objects are written
 *     and read using server-side encryption with a caller-provided key (SSE-C).
 * @param defaultsMode Defaults mode of the AWS SDK client. If empty, {@link DefaultsMode#AUTO} is
 *     used, which probes the EC2 instance metadata endpoint to detect the runtime environment and
 *     can block for a couple of seconds when not running on AWS.
 * @param waitForReplication When enabled, a backup is only saved once every one of its objects has
 *     been replicated by the bucket's own replication to the replica site, as reported by the
 *     {@code x-amz-replication-status} of each object. Requires replication to be configured on the
 *     bucket.
 * @param replicationPollInterval How often to check the replication status of objects that are
 *     still pending replication. Only used when {@code waitForReplication} is enabled.
 * @param replicationTimeout How long to wait for all objects of a backup to be replicated before
 *     the backup fails. Only used when {@code waitForReplication} is enabled.
 * @see <a
 *     href=https://docs.aws.amazon.com/AmazonS3/latest/userguide/mpu-abort-incomplete-mpu-lifecycle-config.html>
 *     Configuring a bucket lifecycle configuration to delete incomplete multipart uploads</a>
 * @see <a
 *     href=https://docs.aws.amazon.com/sdk-for-java/latest/developer-guide/region-selection.html#automatically-determine-the-aws-region-from-the-environment>
 *     Automatically determine the Region from the environment</a>
 * @see software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider
 * @see <a
 *     href=https://docs.aws.amazon.com/AmazonS3/latest/userguide/access-bucket-intro.html>Differences
 *     between path-style and virtual-hosted-style access</a>
 */
public record S3BackupConfig(
    String bucketName,
    Optional<String> endpoint,
    Optional<String> region,
    Optional<Credentials> credentials,
    Optional<Duration> apiCallTimeout,
    boolean forcePathStyleAccess,
    Optional<String> compressionAlgorithm,
    Optional<String> basePath,
    Integer maxConcurrentConnections,
    Duration connectionAcquisitionTimeout,
    boolean supportLegacyMd5,
    Optional<String> ssecKey,
    Optional<Duration> readTimeout,
    Optional<Duration> writeTimeout,
    DefaultsMode defaultsMode,
    boolean waitForReplication,
    Duration replicationPollInterval,
    Duration replicationTimeout) {

  public static final Duration DEFAULT_REPLICATION_POLL_INTERVAL = Duration.ofSeconds(5);
  public static final Duration DEFAULT_REPLICATION_TIMEOUT = Duration.ofMinutes(15);

  public S3BackupConfig {
    if (bucketName == null || bucketName.isEmpty()) {
      throw new IllegalArgumentException("Bucket name must not be empty.");
    }
    if (compressionAlgorithm.isPresent()) {
      final var inputAlgorithms =
          CompressorStreamFactory.getSingleton().getInputStreamCompressorNames();
      final var outputAlgorithms =
          CompressorStreamFactory.getSingleton().getOutputStreamCompressorNames();
      final var supported = new HashSet<>(inputAlgorithms);
      supported.retainAll(outputAlgorithms);

      if (!supported.contains(compressionAlgorithm.get())) {
        throw new IllegalArgumentException(
            "Can't use compression algorithm %s. Only supports %s"
                .formatted(compressionAlgorithm.get(), supported));
      }
    }
    basePath = BackupStorePaths.sanitizeBasePath(basePath.orElse(null));
    ssecKey.ifPresent(SseCKey::decodeAndValidate);
    if (replicationPollInterval == null
        || replicationPollInterval.isNegative()
        || replicationPollInterval.isZero()) {
      throw new IllegalArgumentException(
          "Replication poll interval must be positive, but was %s."
              .formatted(replicationPollInterval));
    }
    if (replicationTimeout == null || replicationTimeout.isNegative()) {
      throw new IllegalArgumentException(
          "Replication timeout must not be negative, but was %s.".formatted(replicationTimeout));
    }
  }

  @Override
  public String toString() {
    return "S3BackupConfig{"
        + "bucketName='"
        + bucketName
        + '\''
        + ", endpoint="
        + endpoint
        + ", region="
        + region
        + ", credentials="
        + credentials
        + ", apiCallTimeout="
        + apiCallTimeout
        + ", forcePathStyleAccess="
        + forcePathStyleAccess
        + ", compressionAlgorithm="
        + compressionAlgorithm
        + ", basePath="
        + basePath
        + ", maxConcurrentConnections="
        + maxConcurrentConnections
        + ", connectionAcquisitionTimeout="
        + connectionAcquisitionTimeout
        + ", supportLegacyMd5="
        + supportLegacyMd5
        + ", ssecKey="
        + ssecKey.map(key -> "<redacted>")
        + ", readTimeout="
        + readTimeout
        + ", writeTimeout="
        + writeTimeout
        + ", defaultsMode="
        + defaultsMode
        + ", waitForReplication="
        + waitForReplication
        + ", replicationPollInterval="
        + replicationPollInterval
        + ", replicationTimeout="
        + replicationTimeout
        + '}';
  }

  public static class Builder {

    private @Nullable String bucketName;
    private @Nullable String endpoint;
    private @Nullable String region;
    private @Nullable Duration apiCallTimeoutMs;
    private boolean forcePathStyleAccess = false;
    private @Nullable String compressionAlgorithm;
    private @Nullable Credentials credentials;
    private @Nullable String basePath;
    private boolean supportLegacyMd5 = false;
    private @Nullable String ssecKey;
    private @Nullable Duration readTimeout;
    private @Nullable Duration writeTimeout;
    private DefaultsMode defaultsMode = DefaultsMode.defaultValue();
    private boolean waitForReplication = false;
    private Duration replicationPollInterval = DEFAULT_REPLICATION_POLL_INTERVAL;
    private Duration replicationTimeout = DEFAULT_REPLICATION_TIMEOUT;

    /** Default from `SdkHttpConfigurationOption.MAX_CONNECTIONS` */
    private Integer maxConcurrentConnections = 50;

    /** Default from `SdkHttpConfigurationOption.DEFAULT_CONNECTION_ACQUIRE_TIMEOUT` */
    private Duration connectionAcquisitionTimeout = Duration.ofSeconds(45);

    public Builder withBucketName(final String bucketName) {
      this.bucketName = bucketName;
      return this;
    }

    public Builder withEndpoint(final String endpoint) {
      this.endpoint = endpoint;
      return this;
    }

    public Builder withRegion(final String region) {
      this.region = region;
      return this;
    }

    public Builder withCredentials(final String accessKey, final String secretKey) {
      credentials = new Credentials(accessKey, secretKey);
      return this;
    }

    public Builder withApiCallTimeout(final Duration apiCallTimeoutMs) {
      this.apiCallTimeoutMs = apiCallTimeoutMs;
      return this;
    }

    public Builder forcePathStyleAccess(final boolean forcePathStyleAccess) {
      this.forcePathStyleAccess = forcePathStyleAccess;
      return this;
    }

    public Builder withCompressionAlgorithm(final String compressionAlgorithm) {
      this.compressionAlgorithm = compressionAlgorithm;
      return this;
    }

    public Builder withBasePath(final String basePath) {
      this.basePath = basePath;
      return this;
    }

    public Builder withMaxConcurrentConnections(final Integer maxConcurrentConnections) {
      this.maxConcurrentConnections = maxConcurrentConnections;
      return this;
    }

    public Builder withConnectionAcquisitionTimeout(final Duration connectionAcquisitionTimeout) {
      this.connectionAcquisitionTimeout = connectionAcquisitionTimeout;
      return this;
    }

    public Builder withSupportLegacyMd5(final boolean useMd5LegacyPlugin) {
      supportLegacyMd5 = useMd5LegacyPlugin;
      return this;
    }

    public Builder withSsecKey(final String ssecKey) {
      this.ssecKey = ssecKey;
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

    public Builder withDefaultsMode(final DefaultsMode defaultsMode) {
      this.defaultsMode = defaultsMode;
      return this;
    }

    public Builder withWaitForReplication(final boolean waitForReplication) {
      this.waitForReplication = waitForReplication;
      return this;
    }

    public Builder withReplicationPollInterval(final Duration replicationPollInterval) {
      this.replicationPollInterval = replicationPollInterval;
      return this;
    }

    public Builder withReplicationTimeout(final Duration replicationTimeout) {
      this.replicationTimeout = replicationTimeout;
      return this;
    }

    public S3BackupConfig build() {
      if (bucketName == null) {
        throw new IllegalArgumentException("Bucket name must not be empty.");
      }
      return new S3BackupConfig(
          bucketName,
          Optional.ofNullable(endpoint),
          Optional.ofNullable(region),
          Optional.ofNullable(credentials),
          Optional.ofNullable(apiCallTimeoutMs),
          forcePathStyleAccess,
          Optional.ofNullable(compressionAlgorithm),
          Optional.ofNullable(basePath),
          maxConcurrentConnections,
          connectionAcquisitionTimeout,
          supportLegacyMd5,
          Optional.ofNullable(ssecKey),
          Optional.ofNullable(readTimeout),
          Optional.ofNullable(writeTimeout),
          defaultsMode,
          waitForReplication,
          replicationPollInterval,
          replicationTimeout);
    }
  }

  record Credentials(String accessKey, String secretKey) {
    @Override
    public String toString() {
      return "Credentials{"
          + "accessKey='"
          + accessKey
          + '\''
          + ", secretKey='"
          + "<redacted>"
          + '\''
          + '}';
    }
  }

  /**
   * Subset of the AWS SDK defaults modes. {@code MOBILE} is intentionally left out: it tunes the
   * client for mobile applications, which a broker is not.
   */
  public enum DefaultsMode {
    LEGACY,
    STANDARD,
    CROSS_REGION,
    IN_REGION,
    AUTO;

    public static DefaultsMode defaultValue() {
      return AUTO;
    }

    public software.amazon.awssdk.awscore.defaultsmode.DefaultsMode toSdk() {
      return switch (this) {
        case LEGACY -> software.amazon.awssdk.awscore.defaultsmode.DefaultsMode.LEGACY;
        case STANDARD -> software.amazon.awssdk.awscore.defaultsmode.DefaultsMode.STANDARD;
        case CROSS_REGION -> software.amazon.awssdk.awscore.defaultsmode.DefaultsMode.CROSS_REGION;
        case IN_REGION -> software.amazon.awssdk.awscore.defaultsmode.DefaultsMode.IN_REGION;
        case AUTO -> software.amazon.awssdk.awscore.defaultsmode.DefaultsMode.AUTO;
      };
    }
  }
}
