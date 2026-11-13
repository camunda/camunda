/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import io.camunda.zeebe.db.AccessMetricsConfiguration;
import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.DbKey;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.RawAccessibleDb;
import io.camunda.zeebe.db.RawDbAccess;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDbException;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.FineGrainedColumnFamilyMetrics;
import io.camunda.zeebe.db.impl.NoopColumnFamilyMetrics;
import io.camunda.zeebe.db.impl.rocksdb.DbNullKey;
import io.camunda.zeebe.db.impl.rocksdb.Loggers;
import io.camunda.zeebe.db.impl.rocksdb.PrefixReadOptions;
import io.camunda.zeebe.db.impl.rocksdb.RocksDbConfiguration;
import io.camunda.zeebe.db.impl.rocksdb.metrics.RocksDBMetricExporter;
import io.camunda.zeebe.protocol.EnumValue;
import io.camunda.zeebe.protocol.ScopedColumnFamily;
import io.camunda.zeebe.util.VisibleForTesting;
import io.camunda.zeebe.util.micrometer.MicrometerUtil;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.jspecify.annotations.Nullable;
import org.rocksdb.Checkpoint;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.CompactRangeOptions;
import org.rocksdb.FlushOptions;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;
import org.rocksdb.RocksObject;
import org.rocksdb.Statistics;
import org.rocksdb.WriteOptions;
import org.slf4j.Logger;

public class ZeebeTransactionDb<
        ColumnFamilyNames extends Enum<? extends EnumValue> & EnumValue & ScopedColumnFamily>
    implements RawAccessibleDb<ColumnFamilyNames> {

  private static final Logger LOG = Loggers.DB_LOGGER;
  private static final String ERROR_MESSAGE_CLOSE_RESOURCE =
      "Expected to close RocksDB resource successfully, but exception was thrown. Will continue to close remaining resources.";
  private final RocksDB rocksDB;
  private final List<AutoCloseable> closables;
  private final ReadOptions prefixReadOptions;
  private final ReadOptions defaultReadOptions;
  private final WriteOptions defaultWriteOptions;
  private final ColumnFamilyHandle defaultHandle;
  private final long defaultNativeHandle;
  private final ConsistencyChecksSettings consistencyChecksSettings;
  private final AccessMetricsConfiguration accessMetricsConfiguration;
  private final MeterRegistry meterRegistry;
  private final RocksDBMetricExporter metricExporter;
  private final RawDbAccess rawAccess;

  protected ZeebeTransactionDb(
      final ColumnFamilyHandle defaultHandle,
      final RocksDB rocksDB,
      final List<AutoCloseable> closables,
      final RocksDbConfiguration rocksDbConfiguration,
      final ConsistencyChecksSettings consistencyChecksSettings,
      final AccessMetricsConfiguration accessMetricsConfiguration,
      final MeterRegistry meterRegistry,
      final @Nullable Statistics statistics) {
    this.defaultHandle = defaultHandle;
    defaultNativeHandle = getNativeHandle(defaultHandle);
    this.rocksDB = rocksDB;
    this.closables = closables;
    this.consistencyChecksSettings = consistencyChecksSettings;
    this.accessMetricsConfiguration = accessMetricsConfiguration;
    this.meterRegistry = meterRegistry;
    metricExporter = new RocksDBMetricExporter(meterRegistry, statistics);

    prefixReadOptions = PrefixReadOptions.readOptions();
    closables.add(prefixReadOptions);
    defaultReadOptions = new ReadOptions();
    closables.add(defaultReadOptions);
    defaultWriteOptions = new WriteOptions().setDisableWAL(rocksDbConfiguration.isWalDisabled());
    closables.add(defaultWriteOptions);

    rawAccess =
        new RocksDbRawAccess(
            rocksDB,
            defaultHandle,
            defaultReadOptions,
            prefixReadOptions,
            defaultWriteOptions,
            this::createSnapshot);
  }

  public static <
          ColumnFamilyNames extends Enum<? extends EnumValue> & EnumValue & ScopedColumnFamily>
      ZeebeTransactionDb<ColumnFamilyNames> openTransactionalDb(
          final RocksDbOptions options,
          final String path,
          final List<AutoCloseable> closables,
          final RocksDbConfiguration rocksDbConfiguration,
          final ConsistencyChecksSettings consistencyChecksSettings,
          final AccessMetricsConfiguration metrics,
          final Supplier<MeterRegistry> meterRegistryFactory)
          throws RocksDBException {
    final var cfDescriptors =
        Arrays.asList(
            new ColumnFamilyDescriptor(RocksDB.DEFAULT_COLUMN_FAMILY, options.cfOptions()));
    final List<ColumnFamilyHandle> cfHandles = new ArrayList<>();
    final RocksDB rocksDB = RocksDB.open(options.dbOptions(), path, cfDescriptors, cfHandles);
    closables.add(rocksDB);

    if (cfHandles.size() != 1) {
      throw new IllegalStateException(
          "Expected a handle for the default column family but found %d handles"
              .formatted(cfHandles.size()));
    }

    final ColumnFamilyHandle defaultColumnFamilyHandle = cfHandles.getFirst();
    closables.add(defaultColumnFamilyHandle);

    final var meterRegistry = meterRegistryFactory.get();
    closables.add(() -> MicrometerUtil.close(meterRegistry));

    return new ZeebeTransactionDb<>(
        defaultColumnFamilyHandle,
        rocksDB,
        closables,
        rocksDbConfiguration,
        consistencyChecksSettings,
        metrics,
        meterRegistry,
        options.statistics());
  }

  static long getNativeHandle(final RocksObject object) {
    try {
      return RocksDbInternal.nativeHandle.getLong(object);
    } catch (final IllegalAccessException e) {
      throw new RuntimeException(
          "Unexpected error occurred trying to access private nativeHandle_ field", e);
    }
  }

  protected ReadOptions getPrefixReadOptions() {
    return prefixReadOptions;
  }

  protected ColumnFamilyHandle getDefaultHandle() {
    return defaultHandle;
  }

  protected long getReadOptionsNativeHandle() {
    return getNativeHandle(defaultReadOptions);
  }

  protected long getDefaultNativeHandle() {
    return defaultNativeHandle;
  }

  @Override
  public RawDbAccess rawAccess() {
    return rawAccess;
  }

  @Override
  public ConsistencyChecksSettings consistencyChecksSettings() {
    return consistencyChecksSettings;
  }

  @Override
  public <KeyType extends DbKey, ValueType extends DbValue>
      ColumnFamily<KeyType, ValueType> createColumnFamily(
          final ColumnFamilyNames columnFamily,
          final TransactionContext context,
          final KeyType keyInstance,
          final ValueType valueInstance) {
    final var metrics =
        switch (accessMetricsConfiguration.kind()) {
          case NONE -> new NoopColumnFamilyMetrics();
          case FINE -> new FineGrainedColumnFamilyMetrics(columnFamily, meterRegistry);
        };
    return new TransactionalColumnFamily<>(
        this,
        consistencyChecksSettings,
        columnFamily,
        context,
        keyInstance,
        valueInstance,
        metrics);
  }

  @Override
  public void createSnapshot(final File snapshotDir) {
    try (final Checkpoint checkpoint = Checkpoint.create(rocksDB)) {
      try {
        checkpoint.createCheckpoint(snapshotDir.getAbsolutePath());
      } catch (final RocksDBException rocksException) {
        throw new ZeebeDbException(
            String.format("Failed to take snapshot in path %s.", snapshotDir), rocksException);
      }
    }
  }

  /**
   * Rewrites all data into compressed, target-sized SST files. The bottommost level is forced to be
   * compacted, as otherwise RocksDB trivially moves a lone L0 file down without rewriting (and thus
   * without compressing or splitting) it.
   */
  public void compactAll() {
    try (final var options =
        new CompactRangeOptions()
            .setBottommostLevelCompaction(CompactRangeOptions.BottommostLevelCompaction.kForce)) {
      rocksDB.compactRange(defaultHandle, null, null, options);
    } catch (final RocksDBException e) {
      throw new ZeebeDbException("Failed to compact the database.", e);
    }
  }

  /**
   * Writes the memtable to an SST file and waits until it is done, instead of leaving the moment to
   * RocksDB.
   */
  @VisibleForTesting
  public void flush() {
    try (final var options = new FlushOptions().setWaitForFlush(true)) {
      rocksDB.flush(options, defaultHandle);
    } catch (final RocksDBException e) {
      throw new ZeebeDbException("Failed to flush the database.", e);
    }
  }

  @Override
  public Optional<String> getProperty(final String propertyName) {
    String propertyValue = null;
    try {
      propertyValue = rocksDB.getProperty(defaultHandle, propertyName);
    } catch (final RocksDBException rde) {
      LOG.debug(rde.getMessage(), rde);
    }
    return Optional.ofNullable(propertyValue);
  }

  @Override
  public TransactionContext createContext() {
    final var zeebeTransaction = new ZeebeTransaction(rocksDB, defaultWriteOptions);
    closables.add(zeebeTransaction);
    return new DefaultTransactionContext(zeebeTransaction);
  }

  @Override
  public boolean isEmpty(
      final ColumnFamilyNames columnFamilyName, final TransactionContext context) {
    return createColumnFamily(columnFamilyName, context, DbNullKey.INSTANCE, DbNil.INSTANCE)
        .isEmpty();
  }

  @Override
  public MeterRegistry getMeterRegistry() {
    return meterRegistry;
  }

  @Override
  public void exportMetrics() {
    metricExporter.exportMetrics(rocksDB);
  }

  @Override
  public void close() {
    // Correct order of closing
    // 1. transaction
    // 2. options
    // 3. column family handles
    // 4. database
    // 5. db options
    // 6. column family options
    // https://github.com/facebook/rocksdb/wiki/RocksJava-Basics#opening-a-database-with-column-families
    Collections.reverse(closables);
    closables.forEach(
        closable -> {
          try {
            closable.close();
          } catch (final Exception e) {
            LOG.error(ERROR_MESSAGE_CLOSE_RESOURCE, e);
          }
        });
  }
}
