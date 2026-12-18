/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.db.impl.rocksdb.transaction;

import static io.camunda.zeebe.util.buffer.BufferUtil.startsWith;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.ColumnFamilyMetrics;
import io.camunda.zeebe.db.ConsistencyChecksSettings;
import io.camunda.zeebe.db.ContainsForeignKeys;
import io.camunda.zeebe.db.DbKey;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.KeyValuePairVisitor;
import io.camunda.zeebe.db.KeyVisitor;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDbInconsistentException;
import io.camunda.zeebe.db.impl.rocksdb.DbNullKey;
import io.camunda.zeebe.protocol.ColumnFamilyScope;
import io.camunda.zeebe.protocol.EnumValue;
import io.camunda.zeebe.protocol.ScopedColumnFamily;
import java.nio.ByteBuffer;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.agrona.collections.MutableLong;
import org.agrona.collections.MutableReference;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.Nullable;
import org.rocksdb.ReadOptions;
import org.rocksdb.RocksIterator;

/**
 * Some code conventions that we should follow here:
 *
 * <ul>
 *   <li>Public methods ensure that a transaction is open by using {@link
 *       TransactionalColumnFamily#ensureInOpenTransaction}, private methods can assume that a
 *       transaction is already open and don't need to call ensureInOpenTransaction.
 *   <li>Iteration is implemented in terms of {@link TransactionalColumnFamily#forEachInPrefix} to
 *       depend difficult to follow call chains between the different public methods such as {@link
 *       TransactionalColumnFamily#forEach(Consumer)} and {@link
 *       TransactionalColumnFamily#whileEqualPrefix(DbKey, BiConsumer)}
 * </ul>
 */
class TransactionalColumnFamily<
        ColumnFamilyNames extends Enum<? extends EnumValue> & EnumValue & ScopedColumnFamily,
        KeyType extends DbKey,
        ValueType extends DbValue>
    implements ColumnFamily<KeyType, ValueType> {

  private final ZeebeTransactionDb<ColumnFamilyNames> transactionDb;
  private final ConsistencyChecksSettings consistencyChecksSettings;
  private final ColumnFamilyNames columnFamily;
  private final TransactionContext context;
  private final ValueType valueInstance;
  private final KeyType keyInstance;
  private final ColumnFamilyContext columnFamilyContext;
  private final ForeignKeyChecker foreignKeyChecker;
  private final ColumnFamilyMetrics metrics;

  TransactionalColumnFamily(
      final ZeebeTransactionDb<ColumnFamilyNames> transactionDb,
      final ConsistencyChecksSettings consistencyChecksSettings,
      final ColumnFamilyNames columnFamily,
      final TransactionContext context,
      final KeyType keyInstance,
      final ValueType valueInstance,
      final ColumnFamilyMetrics metrics) {
    this.transactionDb = transactionDb;
    this.consistencyChecksSettings = consistencyChecksSettings;
    this.columnFamily = columnFamily;
    this.context = context;
    this.keyInstance = keyInstance;
    this.valueInstance = valueInstance;
    this.metrics = metrics;
    columnFamilyContext = new ColumnFamilyContext(columnFamily.getValue());
    foreignKeyChecker = new ForeignKeyChecker(transactionDb, consistencyChecksSettings);
  }

  @Override
  public void insert(final KeyType key, final ValueType value) {
    try (final var timer = metrics.measurePutLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var valueLength = columnFamilyContext.writeValue(value);

            assertKeyDoesNotExist(transaction);
            assertForeignKeysExist(transaction, key, value);
            transaction.put(
                transactionDb.getDefaultNativeHandle(),
                columnFamilyContext.getKeyBufferArray(),
                columnFamilyContext.getKeyLength(),
                columnFamilyContext.getValueBufferArray(),
                valueLength);
          });
    }
  }

  @Override
  public void update(final KeyType key, final ValueType value) {
    try (final var timer = metrics.measurePutLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var valueLength = columnFamilyContext.writeValue(value);
            assertKeyExists(transaction);
            assertForeignKeysExist(transaction, key, value);
            transaction.put(
                transactionDb.getDefaultNativeHandle(),
                columnFamilyContext.getKeyBufferArray(),
                columnFamilyContext.getKeyLength(),
                columnFamilyContext.getValueBufferArray(),
                valueLength);
          });
    }
  }

  @Override
  public void upsert(final KeyType key, final ValueType value) {
    try (final var timer = metrics.measurePutLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var valueLength = columnFamilyContext.writeValue(value);
            assertForeignKeysExist(transaction, key, value);
            transaction.put(
                transactionDb.getDefaultNativeHandle(),
                columnFamilyContext.getKeyBufferArray(),
                columnFamilyContext.getKeyLength(),
                columnFamilyContext.getValueBufferArray(),
                valueLength);
          });
    }
  }

  @Override
  public @Nullable ValueType get(final KeyType key) {
    try (final var timer = metrics.measureGetLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var value =
                transaction.get(
                    transactionDb.getDefaultNativeHandle(),
                    transactionDb.getReadOptionsNativeHandle(),
                    columnFamilyContext.getKeyBufferArray(),
                    columnFamilyContext.getKeyLength());
            columnFamilyContext.wrapValueView(value);
          });
      final var valueBuffer = columnFamilyContext.getValueView();
      if (valueBuffer != null) {
        valueInstance.wrap(valueBuffer, 0, valueBuffer.capacity());
        return valueInstance;
      }
      return null;
    }
  }

  @Override
  public @Nullable ValueType get(final KeyType key, final Supplier<ValueType> valueSupplier) {
    final var result = new MutableReference<ValueType>();
    try (final var timer = metrics.measureGetLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var valueBytes =
                transaction.get(
                    transactionDb.getDefaultNativeHandle(),
                    transactionDb.getReadOptionsNativeHandle(),
                    columnFamilyContext.getKeyBufferArray(),
                    columnFamilyContext.getKeyLength());
            if (valueBytes != null) {
              final var newValue = valueSupplier.get();
              newValue.wrap(new UnsafeBuffer(valueBytes), 0, valueBytes.length);
              result.set(newValue);
            }
          });
      return result.get();
    }
  }

  @Override
  public void forEach(final Consumer<ValueType> consumer) {
    ensureInOpenTransaction(
        transaction ->
            forEachInPrefix(
                new DbNullKey(),
                (k, v) -> {
                  consumer.accept(v);
                  return true;
                }));
  }

  @Override
  public void forEach(final BiConsumer<KeyType, ValueType> consumer) {
    ensureInOpenTransaction(
        transaction ->
            forEachInPrefix(
                new DbNullKey(),
                (k, v) -> {
                  consumer.accept(k, v);
                  return true;
                }));
  }

  @Override
  public void whileTrue(
      final @Nullable KeyType startAtKey, final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(transaction -> forEachInPrefix(startAtKey, new DbNullKey(), visitor));
  }

  @Override
  public void whileTrue(final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(transaction -> forEachInPrefix(new DbNullKey(), visitor));
  }

  @Override
  public void whileEqualPrefix(
      final DbKey keyPrefix, final BiConsumer<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(
        transaction ->
            forEachInPrefix(
                keyPrefix,
                (k, v) -> {
                  visitor.accept(k, v);
                  return true;
                }));
  }

  @Override
  public void whileEqualPrefix(
      final DbKey keyPrefix, final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(transaction -> forEachInPrefix(keyPrefix, visitor));
  }

  @Override
  public void whileEqualPrefix(
      final DbKey keyPrefix,
      final @Nullable KeyType startAtKey,
      final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(transaction -> forEachInPrefix(startAtKey, keyPrefix, visitor));
  }

  @Override
  public void whileTrueReverse(
      final KeyType startAtKey, final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    ensureInOpenTransaction(
        transaction -> forEachInPrefixReverse(startAtKey, new DbNullKey(), visitor));
  }

  // ---- Key-only iteration methods ----

  @Override
  public void forEachKey(final Consumer<KeyType> consumer) {
    ensureInOpenTransaction(
        transaction ->
            forEachKeyInPrefix(
                new DbNullKey(),
                k -> {
                  consumer.accept(k);
                  return true;
                }));
  }

  @Override
  public void whileTrue(final KeyVisitor<KeyType> visitor) {
    ensureInOpenTransaction(transaction -> forEachKeyInPrefix(new DbNullKey(), visitor));
  }

  @Override
  public void whileTrue(final KeyType startAtKey, final KeyVisitor<KeyType> visitor) {
    ensureInOpenTransaction(
        transaction -> forEachKeyInPrefix(startAtKey, new DbNullKey(), visitor));
  }

  @Override
  public void whileEqualPrefix(final DbKey keyPrefix, final Consumer<KeyType> visitor) {
    ensureInOpenTransaction(
        transaction ->
            forEachKeyInPrefix(
                keyPrefix,
                k -> {
                  visitor.accept(k);
                  return true;
                }));
  }

  @Override
  public void whileEqualPrefix(final DbKey keyPrefix, final KeyVisitor<KeyType> visitor) {
    ensureInOpenTransaction(transaction -> forEachKeyInPrefix(keyPrefix, visitor));
  }

  @Override
  public void whileEqualPrefix(
      final DbKey keyPrefix, final KeyType startAtKey, final KeyVisitor<KeyType> visitor) {
    ensureInOpenTransaction(transaction -> forEachKeyInPrefix(startAtKey, keyPrefix, visitor));
  }

  @Override
  public void whileTrueReverse(final KeyType startAtKey, final KeyVisitor<KeyType> visitor) {
    ensureInOpenTransaction(
        transaction -> forEachKeyInPrefixReverse(startAtKey, new DbNullKey(), visitor));
  }

  @Override
  public void deleteExisting(final KeyType key) {
    try (final var timer = metrics.measureDeleteLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            assertKeyExists(transaction);
            transaction.delete(
                transactionDb.getDefaultNativeHandle(),
                columnFamilyContext.getKeyBufferArray(),
                columnFamilyContext.getKeyLength());
          });
    }
  }

  @Override
  public void deleteIfExists(final KeyType key) {
    try (final var timer = metrics.measureDeleteLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            transaction.delete(
                transactionDb.getDefaultNativeHandle(),
                columnFamilyContext.getKeyBufferArray(),
                columnFamilyContext.getKeyLength());
          });
    }
  }

  @Override
  public boolean exists(final KeyType key) {
    try (final var timer = metrics.measureGetLatency()) {
      ensureInOpenTransaction(
          transaction -> {
            columnFamilyContext.writeKey(key);
            final var value =
                transaction.get(
                    transactionDb.getDefaultNativeHandle(),
                    transactionDb.getReadOptionsNativeHandle(),
                    columnFamilyContext.getKeyBufferArray(),
                    columnFamilyContext.getKeyLength());
            columnFamilyContext.wrapValueView(value);
          });
      return !columnFamilyContext.isValueViewEmpty();
    }
  }

  @Override
  public boolean isEmpty() {
    try (final var timer = metrics.measureIterateLatency()) {
      return countInOpenTransaction(new DbNullKey(), true) == 0;
    }
  }

  @Override
  public long count() {
    return countInOpenTransaction(new DbNullKey(), false);
  }

  @Override
  public long countEqualPrefix(final DbKey prefix) {
    return countInOpenTransaction(prefix, false);
  }

  private long countInOpenTransaction(final DbKey prefix, final boolean stopAtFirst) {
    final var count = new MutableLong(0);
    ensureInOpenTransaction(transaction -> count.set(countEachInPrefix(prefix, stopAtFirst)));
    return count.get();
  }

  private void assertForeignKeysExist(final ZeebeTransaction transaction, final Object... keys)
      throws Exception {
    if (!consistencyChecksSettings.enableForeignKeyChecks()) {
      return;
    }
    for (final var key : keys) {
      if (key instanceof final ContainsForeignKeys containsForeignKey) {
        foreignKeyChecker.assertExists(transaction, containsForeignKey);
      }
    }
  }

  private void assertKeyDoesNotExist(final ZeebeTransaction transaction) throws Exception {
    if (!consistencyChecksSettings.enablePreconditions()) {
      return;
    }
    final var value =
        transaction.get(
            transactionDb.getDefaultNativeHandle(),
            transactionDb.getReadOptionsNativeHandle(),
            columnFamilyContext.getKeyBufferArray(),
            columnFamilyContext.getKeyLength());
    if (value != null) {
      throw new ZeebeDbInconsistentException(
          "Key " + keyInstance + " in ColumnFamily " + columnFamily + " already exists");
    }
  }

  private void assertKeyExists(final ZeebeTransaction transaction) throws Exception {
    if (!consistencyChecksSettings.enablePreconditions()) {
      return;
    }
    final var value =
        transaction.get(
            transactionDb.getDefaultNativeHandle(),
            transactionDb.getReadOptionsNativeHandle(),
            columnFamilyContext.getKeyBufferArray(),
            columnFamilyContext.getKeyLength());
    if (value == null) {
      throw new ZeebeDbInconsistentException(
          "Key " + keyInstance + " in ColumnFamily " + columnFamily + " does not exist");
    }
  }

  /**
   * Make sure to use this method in all public methods of this class to ensure that all operations
   * on the column family occur inside a transaction. Within private methods we can assume that a
   * transaction was already opened.
   */
  private void ensureInOpenTransaction(final TransactionConsumer operation) {
    context.runInTransaction(
        () -> operation.run((ZeebeTransaction) context.getCurrentTransaction()));
  }

  RocksIterator newIterator(final TransactionContext context, final ReadOptions options) {
    final var currentTransaction = (ZeebeTransaction) context.getCurrentTransaction();
    return currentTransaction.newIterator(options, transactionDb.getDefaultHandle());
  }

  /**
   * This is the preferred method to implement methods that iterate over a column family.
   *
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all kv pairs where the key matches the given prefix. The visitor can
   *     indicate whether iteration should continue or not, see {@link KeyValuePairVisitor}.
   */
  private void forEachInPrefix(
      final DbKey prefix, final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    forEachInPrefix(prefix, prefix, visitor);
  }

  /**
   * This is the preferred method to implement methods that iterate over a column family.
   *
   * @param startAt seek to this key before starting iteration. If null, seek to {@code prefix}
   *     instead.
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all kv pairs where the key matches the given prefix. The visitor can
   *     indicate whether iteration should continue or not, see {@link KeyValuePairVisitor}.
   */
  private void forEachInPrefix(
      final @Nullable DbKey startAt,
      final DbKey prefix,
      final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    try (final var timer = metrics.measureIterateLatency()) {
      final var seekTarget = Objects.requireNonNullElse(startAt, prefix);
      requireNonNull(prefix);
      requireNonNull(visitor);

      /*
       * NOTE: it doesn't seem possible in Java RocksDB to set a flexible prefix extractor on
       * iterators at the moment, so using prefixes seem to be mostly related to skipping files that
       * do not contain keys with the given prefix (which is useful anyway), but it will still iterate
       * over all keys contained in those files, so we still need to make sure the key actually
       * matches the prefix.
       *
       * <p>While iterating over subsequent keys we have to validate it.
       */
      columnFamilyContext.withPrefixKey(
          prefix,
          (prefixKey, prefixLength) -> {
            try (final RocksIterator iterator =
                newIterator(context, transactionDb.getPrefixReadOptions())) {

              for (iterator.seek(columnFamilyContext.keyWithColumnFamily(seekTarget));
                  iterator.isValid();
                  iterator.next()) {
                final byte[] keyBytes = iterator.key();
                if (!startsWith(prefixKey, 0, prefixLength, keyBytes, 0, keyBytes.length)) {
                  break;
                }

                if (!visit(keyInstance, valueInstance, visitor, keyBytes, iterator.value())) {
                  break;
                }
              }
            }
          });
    }
  }

  /**
   * Reverse counterpart of {@link #forEachInPrefix(DbKey, DbKey, KeyValuePairVisitor)}. Iterates
   * backward over key-value pairs within the given prefix.
   *
   * @param startAt seek to this key before starting reverse iteration.
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all kv pairs where the key matches the given prefix. The visitor can
   *     indicate whether iteration should continue or not, see {@link KeyValuePairVisitor}.
   */
  private void forEachInPrefixReverse(
      final DbKey startAt,
      final DbKey prefix,
      final KeyValuePairVisitor<KeyType, ValueType> visitor) {
    try (final var timer = metrics.measureIterateLatency()) {
      requireNonNull(startAt);
      requireNonNull(prefix);
      requireNonNull(visitor);

      columnFamilyContext.withPrefixKey(
          prefix,
          (prefixKey, prefixLength) -> {
            try (final RocksIterator iterator =
                newIterator(context, transactionDb.getPrefixReadOptions())) {

              final var seekTarget = columnFamilyContext.keyWithColumnFamily(startAt);

              for (iterator.seekForPrev(seekTarget); iterator.isValid(); iterator.prev()) {
                final byte[] keyBytes = iterator.key();
                if (!startsWith(prefixKey, 0, prefixLength, keyBytes, 0, keyBytes.length)) {
                  break;
                }

                if (!visit(keyInstance, valueInstance, visitor, keyBytes, iterator.value())) {
                  break;
                }
              }
            }
          });
    }
  }

  /**
   * This is the preferred method to implement methods that count entries in a column family.
   *
   * <p>It iterates over each entry without deserializing the value. If you need a value consider
   * using {@link #forEachInPrefix}.
   *
   * @param prefix of all keys that are iterated over.
   * @param stopAtFirst whether to stop after finding the first matching key
   */
  private long countEachInPrefix(final DbKey prefix, final boolean stopAtFirst) {
    requireNonNull(prefix);

    final var count = new MutableLong(0);

    /*
     * NOTE: it doesn't seem possible in Java RocksDB to set a flexible prefix extractor on
     * iterators at the moment, so using prefixes seem to be mostly related to skipping files that
     * do not contain keys with the given prefix (which is useful anyway), but it will still iterate
     * over all keys contained in those files, so we still need to make sure the key actually
     * matches the prefix.
     *
     * <p>While iterating over subsequent keys we have to validate it.
     */
    columnFamilyContext.withPrefixKey(
        prefix,
        (prefixKey, prefixLength) -> {
          try (final RocksIterator iterator =
              newIterator(context, transactionDb.getPrefixReadOptions())) {

            // No visitor can retain or overwrite the key buffer here. Keep the seek prefix
            // separate and bound both JNI calls by its length, not the buffers' capacities.
            final byte[] keyBytes = columnFamilyContext.keyScratch(prefixLength);
            for (iterator.seek(ByteBuffer.wrap(prefixKey, 0, prefixLength));
                iterator.isValid();
                iterator.next()) {
              final int keyLength = iterator.key(keyBytes, 0, prefixLength);
              if (!startsWith(prefixKey, 0, prefixLength, keyBytes, 0, keyLength)) {
                break;
              }
              count.increment();
              if (stopAtFirst) {
                break;
              }
            }
          }
        });

    return count.get();
  }

  /**
   * Key-only counterpart of {@link #forEachInPrefix(DbKey, KeyValuePairVisitor)}. Iterates over
   * keys within the given prefix without reading values from the database.
   *
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all keys that match the given prefix. The visitor can indicate
   *     whether iteration should continue or not, see {@link KeyVisitor}.
   */
  private void forEachKeyInPrefix(final DbKey prefix, final KeyVisitor<KeyType> visitor) {
    forEachKeyInPrefix(prefix, prefix, visitor);
  }

  /**
   * Key-only counterpart of {@link #forEachInPrefix(DbKey, DbKey, KeyValuePairVisitor)}. Iterates
   * over keys within the given prefix without reading values from the database.
   *
   * @param startAt seek to this key before starting iteration. If null, seek to {@code prefix}
   *     instead.
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all keys that match the given prefix. The visitor can indicate
   *     whether iteration should continue or not, see {@link KeyVisitor}.
   */
  private void forEachKeyInPrefix(
      final DbKey startAt, final DbKey prefix, final KeyVisitor<KeyType> visitor) {
    try (final var timer = metrics.measureIterateLatency()) {
      final var seekTarget = Objects.requireNonNullElse(startAt, prefix);
      requireNonNull(prefix);
      requireNonNull(visitor);

      columnFamilyContext.withPrefixKey(
          prefix,
          (prefixKey, prefixLength) -> {
            try (final RocksIterator iterator =
                newIterator(context, transactionDb.getPrefixReadOptions())) {

              for (iterator.seek(columnFamilyContext.keyWithColumnFamily(seekTarget));
                  iterator.isValid();
                  iterator.next()) {
                final byte[] keyBytes = iterator.key();
                if (!startsWith(prefixKey, 0, prefixLength, keyBytes, 0, keyBytes.length)) {
                  break;
                }

                if (!visitKeyOnly(keyInstance, visitor, keyBytes)) {
                  break;
                }
              }
            }
          });
    }
  }

  /**
   * Key-only counterpart of {@link #forEachInPrefixReverse(DbKey, DbKey, KeyValuePairVisitor)}.
   * Iterates backward over keys within the given prefix without reading values from the database.
   *
   * @param startAt seek to this key before starting reverse iteration.
   * @param prefix of all keys that are iterated over.
   * @param visitor called for all keys that match the given prefix. The visitor can indicate
   *     whether iteration should continue or not, see {@link KeyVisitor}.
   */
  private void forEachKeyInPrefixReverse(
      final DbKey startAt, final DbKey prefix, final KeyVisitor<KeyType> visitor) {
    try (final var timer = metrics.measureIterateLatency()) {
      requireNonNull(startAt);
      requireNonNull(prefix);
      requireNonNull(visitor);

      columnFamilyContext.withPrefixKey(
          prefix,
          (prefixKey, prefixLength) -> {
            try (final RocksIterator iterator =
                newIterator(context, transactionDb.getPrefixReadOptions())) {

              final var seekTarget = columnFamilyContext.keyWithColumnFamily(startAt);

              for (iterator.seekForPrev(seekTarget); iterator.isValid(); iterator.prev()) {
                final byte[] keyBytes = iterator.key();
                if (!startsWith(prefixKey, 0, prefixLength, keyBytes, 0, keyBytes.length)) {
                  break;
                }

                if (!visitKeyOnly(keyInstance, visitor, keyBytes)) {
                  break;
                }
              }
            }
          });
    }
  }

  private boolean visitKeyOnly(
      final KeyType keyInstance, final KeyVisitor<KeyType> visitor, final byte[] keyBytes) {
    columnFamilyContext.wrapKeyView(keyBytes);

    final var keyViewBuffer = requireNonNull(columnFamilyContext.getKeyView());
    keyInstance.wrap(keyViewBuffer, 0, keyViewBuffer.capacity());

    return visitor.visit(keyInstance);
  }

  private boolean visit(
      final KeyType keyInstance,
      final ValueType valueInstance,
      final KeyValuePairVisitor<KeyType, ValueType> iteratorConsumer,
      final byte[] keyBytes,
      final byte[] valueBytes) {
    columnFamilyContext.wrapKeyView(keyBytes);
    columnFamilyContext.wrapValueView(valueBytes);

    final var keyViewBuffer = requireNonNull(columnFamilyContext.getKeyView());
    keyInstance.wrap(keyViewBuffer, 0, keyViewBuffer.capacity());
    final var valueViewBuffer = requireNonNull(columnFamilyContext.getValueView());
    valueInstance.wrap(valueViewBuffer, 0, valueViewBuffer.capacity());

    return iteratorConsumer.visit(keyInstance, valueInstance);
  }

  @Override
  public ColumnFamilyScope partitionScope() {
    return columnFamily.partitionScope();
  }
}
