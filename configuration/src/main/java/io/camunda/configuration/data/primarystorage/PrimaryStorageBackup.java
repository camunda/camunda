/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.data.primarystorage;

import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.backup.Azure;
import io.camunda.configuration.data.primarystorage.backup.Filesystem;
import io.camunda.configuration.data.primarystorage.backup.Gcs;
import io.camunda.configuration.data.primarystorage.backup.S3;
import io.camunda.zeebe.backup.schedule.Schedule;
import io.camunda.zeebe.broker.system.configuration.backup.BackupSchedulerRetentionCfg;
import java.time.Duration;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.context.properties.NestedConfigurationProperty;
import org.springframework.util.unit.DataSize;

public class PrimaryStorageBackup implements Cloneable {
  private static final String PREFIX = "camunda.data.primary-storage.backup";

  private static final Set<String> LEGACY_BROKER_STORE =
      Set.of("zeebe.broker.data.backup.store", "camunda.data.backup.store");

  private static final Set<String> LEGACY_CONTINUOUS_BACKUPS_PROPERTIES =
      Set.of("zeebe.broker.experimental.continuousBackups");

  private static final Set<String> LEGACY_LOG_UPLOAD_INTERVAL_PROPERTIES =
      Set.of("zeebe.broker.data.backup.logUploadInterval");

  /**
   * Set the backup store type. Supported values are [NONE, S3, GCS, AZURE, FILESYSTEM]. Default
   * value is NONE.
   *
   * <ul>
   *   <li>When NONE, no backup store is configured and no backup will be taken.
   *   <li>Use S3 to use any S3 compatible storage
   *       (https://docs.aws.amazon.com/AmazonS3/latest/API/Type_API_Reference.html).
   *   <li>Use GCS to use Google Cloud Storage (https://cloud.google.com/storage/)
   *   <li>Use AZURE to use Azure Storage
   *       (https://learn.microsoft.com/en-us/azure/storage/blobs/storage-blobs-introduction)
   *   <li>Use FILESYSTEM to use filesystem storage
   * </ul>
   *
   * <p>Note: This configuration applies to the backup of primary storage.
   */
  private BackupStoreType store = BackupStoreType.NONE;

  private boolean required = false;
  private boolean continuous = false;
  private String schedule;
  private Duration checkpointInterval;

  /**
   * How often the leader uploads committed Raft log entries to the backup store between backups.
   * Requires {@code camunda.data.primary-storage.backup.continuous} to be {@code true}. When unset,
   * log segments are not uploaded continuously between backups.
   */
  private @Nullable Duration logUploadInterval;

  private long offset;
  private @Nullable Duration readTimeout;
  private @Nullable Duration writeTimeout;

  /**
   * Maximum number of bytes per second that all backups of this broker together read from the local
   * disk to upload them, for example '100MB'. Backups read every journal segment since the last
   * snapshot; without a limit, this can use up the disk throughput when the segments are not in the
   * page cache, so that journal writes wait and all partitions stall. Set it well below the
   * throughput of the data volume, but high enough that the broker can read the latest snapshot and
   * the journal segments since then of all its partitions within the interval between two backups;
   * otherwise each backup takes longer than that interval and the backups fall behind. For example,
   * a broker with 3 partitions that each keep about 2GB of snapshot and segments, and that takes a
   * backup every 5 minutes, needs at least 3 * 2GB / 300s = 20MB per second. The rate must be at
   * least 6554 bytes per second. An upload may pause for up to 10 seconds while it waits for its
   * turn, so keep the write timeout above that. When not set, the read rate is not limited. Only
   * the S3 backup store limits its reads so far; the other backup stores ignore this setting.
   */
  private @Nullable DataSize maxReadRate;

  /** Configuration for backup store AWS S3 */
  @NestedConfigurationProperty private S3 s3 = new S3();

  /** Configuration for backup store GCS */
  @NestedConfigurationProperty private Gcs gcs = new Gcs();

  /** Configuration for backup store Filesystem */
  @NestedConfigurationProperty private Filesystem filesystem = new Filesystem();

  /** Configuration for backup store Azure */
  @NestedConfigurationProperty private Azure azure = new Azure();

  @NestedConfigurationProperty
  private BackupSchedulerRetentionCfg retention = new BackupSchedulerRetentionCfg();

  public S3 getS3() {
    return s3;
  }

  public void setS3(final S3 s3) {
    this.s3 = s3;
  }

  public Gcs getGcs() {
    return gcs;
  }

  public void setGcs(final Gcs gcs) {
    this.gcs = gcs;
  }

  public Filesystem getFilesystem() {
    return filesystem;
  }

  public void setFilesystem(final Filesystem filesystem) {
    this.filesystem = filesystem;
  }

  public Azure getAzure() {
    return azure;
  }

  public void setAzure(final Azure azure) {
    this.azure = azure;
  }

  public BackupStoreType getStore() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".store",
        store,
        BackupStoreType.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_BROKER_STORE);
  }

  public void setStore(final BackupStoreType store) {
    this.store = store;
  }

  public boolean isContinuous() {
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".continuous",
        continuous,
        Boolean.class,
        BackwardsCompatibilityMode.SUPPORTED_ONLY_IF_VALUES_MATCH,
        LEGACY_CONTINUOUS_BACKUPS_PROPERTIES);
  }

  public void setContinuous(final boolean continuous) {
    this.continuous = continuous;
  }

  public boolean isRequired() {
    return required;
  }

  public void setRequired(final boolean required) {
    this.required = required;
  }

  public String getSchedule() {
    return schedule;
  }

  public void setSchedule(final String schedule) {
    this.schedule = schedule;
  }

  public Duration getCheckpointInterval() {
    return checkpointInterval;
  }

  public void setCheckpointInterval(final Duration checkpointInterval) {
    this.checkpointInterval = checkpointInterval;
  }

  public @Nullable Duration getLogUploadInterval() {
    // a per-tenant override is bound into this instance, but the legacy fallback only consults the
    // root key of the global environment, so a bound value must win over the legacy property
    if (logUploadInterval != null) {
      return logUploadInterval;
    }
    return UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
        PREFIX + ".log-upload-interval",
        logUploadInterval,
        Duration.class,
        BackwardsCompatibilityMode.SUPPORTED,
        LEGACY_LOG_UPLOAD_INTERVAL_PROPERTIES);
  }

  public void setLogUploadInterval(final @Nullable Duration logUploadInterval) {
    this.logUploadInterval = logUploadInterval;
  }

  /**
   * Whether the cluster generates backup IDs itself (callers must omit them). Document-based
   * secondary storages (Elasticsearch and OpenSearch) keep caller-chosen IDs, even with continuous
   * backups enabled, because index snapshots are coordinated with the same ID by the operator.
   */
  public boolean generatesBackupIds(final SecondaryStorageType secondaryStorageType) {
    if (secondaryStorageType.isElasticSearch() || secondaryStorageType.isOpenSearch()) {
      return false;
    }
    return isContinuous()
        || !(Schedule.parseSchedule(getSchedule()) instanceof Schedule.NoneSchedule)
        || (getCheckpointInterval() != null && !getCheckpointInterval().isZero());
  }

  public long getOffset() {
    return offset;
  }

  public void setOffset(final long offset) {
    this.offset = offset;
  }

  public @Nullable Duration getReadTimeout() {
    return readTimeout;
  }

  public void setReadTimeout(final @Nullable Duration readTimeout) {
    this.readTimeout = readTimeout;
  }

  public @Nullable Duration getWriteTimeout() {
    return writeTimeout;
  }

  public void setWriteTimeout(final @Nullable Duration writeTimeout) {
    this.writeTimeout = writeTimeout;
  }

  public @Nullable DataSize getMaxReadRate() {
    return maxReadRate;
  }

  public void setMaxReadRate(final @Nullable DataSize maxReadRate) {
    this.maxReadRate = maxReadRate;
  }

  @Override
  public PrimaryStorageBackup clone() {
    try {
      final PrimaryStorageBackup clone = (PrimaryStorageBackup) super.clone();
      // TODO: copy mutable state here, so the clone can't change the internals of the original
      return clone;
    } catch (final CloneNotSupportedException e) {
      throw new AssertionError();
    }
  }

  public BackupSchedulerRetentionCfg getRetention() {
    return retention;
  }

  public void setRetention(final BackupSchedulerRetentionCfg retention) {
    this.retention = retention;
  }

  public enum BackupStoreType {
    /**
     * When type = S3, {@link io.camunda.zeebe.backup.s3.S3BackupStore} will be used as the backup
     * store
     */
    S3,

    /**
     * When type = GCS, {@link io.camunda.zeebe.backup.gcs.GcsBackupStore} will be used as the
     * backup store
     */
    GCS,
    /**
     * When type = AZURE, {@link io.camunda.zeebe.backup.azure.AzureBackupStore} will be used as the
     * backup store
     */
    AZURE,
    /**
     * When type = FILESYSTEM, {@link io.camunda.zeebe.backup.filesystem.FilesystemBackupStore} will
     * be used as the backup store
     */
    FILESYSTEM,

    /** Set type = NONE when no backup store is available. No backup will be taken. */
    NONE;
  }
}
