/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.distribution;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbEnumValue;
import io.camunda.zeebe.db.impl.DbForeignKey;
import io.camunda.zeebe.db.impl.DbInt;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbNil;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.state.mutable.MutableDistributionState;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionHook.Trigger;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.agrona.collections.MutableBoolean;
import org.agrona.collections.MutableLong;
import org.agrona.collections.MutableReference;
import org.slf4j.Logger;

public class DbDistributionState implements MutableDistributionState {
  private static final Logger LOG = Loggers.STREAM_PROCESSING;

  private final DbLong distributionKey;
  private final DbInt partitionKey;
  private final DbCompositeKey<DbForeignKey<DbLong>, DbInt> distributionPartitionKey;

  /** [distribution key | partition id] => [DbNil] */
  private final ColumnFamily<DbCompositeKey<DbForeignKey<DbLong>, DbInt>, DbNil>
      pendingDistributionColumnFamily;

  /** [distribution key | partition id] => [DbNil] */
  private final ColumnFamily<DbCompositeKey<DbForeignKey<DbLong>, DbInt>, DbNil>
      retriableDistributionColumnFamily;

  /** [distribution key] => [persisted command distribution] */
  private final ColumnFamily<DbLong, PersistedCommandDistribution>
      commandDistributionRecordColumnFamily;

  /** [distribution key | trigger] => [hook of the distribution for the trigger] */
  private final ColumnFamily<
          DbCompositeKey<DbForeignKey<DbLong>, DbEnumValue<Trigger>>, PersistedDistributionHook>
      hooksColumnFamily;

  private final DbEnumValue<Trigger> triggerKey;
  private final DbCompositeKey<DbForeignKey<DbLong>, DbEnumValue<Trigger>> distributionHookKey;

  /** [distribution key | partition id] => [DbNil] */
  private final ColumnFamily<DbCompositeKey<DbForeignKey<DbLong>, DbInt>, DbNil>
      pendingCompletionColumnFamily;

  /**
   * [deferral id | distribution key] => [DbNil]: completeCommand knows only the deferral id, so it
   * finds every distribution waiting on it by that prefix.
   */
  private final ColumnFamily<DbCompositeKey<DbString, DbLong>, DbNil>
      deferredByDeferralIdColumnFamily;

  private final DbString deferralId;
  private final DbCompositeKey<DbString, DbLong> deferralIdDistributionKey;

  /**
   * [distribution key] => [deferral id]: acknowledging, the mismatch check and removing a deferral
   * know only the distribution, which the column family above can't find without a scan.
   */
  private final ColumnFamily<DbLong, DbString> deferredByDistributionKeyColumnFamily;

  /**
   * [reference id | distribution key] => [DbNil]: findIncompleteDistribution knows only the
   * reference, so it finds an incomplete distribution of it by that prefix.
   */
  private final ColumnFamily<DbCompositeKey<DbString, DbLong>, DbNil>
      referencedByReferenceIdColumnFamily;

  private final DbString referenceId;
  private final DbCompositeKey<DbString, DbLong> referenceIdDistributionKey;

  /** [distribution key] => [reference id]: COMPLETED knows only the distribution. */
  private final ColumnFamily<DbLong, DbString> referencedByDistributionKeyColumnFamily;

  /** [distribution key | partition id] => [DistributionMetadata] */
  private final ColumnFamily<DbCompositeKey<DbForeignKey<DbLong>, DbInt>, DistributionMetadata>
      distributionMetadataColumnFamily;

  /** [queue id | partition id | distribution key ] => [] */
  private final ColumnFamily<
          DbCompositeKey<DbString, DbCompositeKey<DbInt, DbForeignKey<DbLong>>>, DbNil>
      queuedCommandDistributionColumnFamily;

  private final DbString queueId;
  private final DbCompositeKey<DbString, DbInt> queuePerPartitionKey;
  private final DbCompositeKey<DbString, DbCompositeKey<DbInt, DbForeignKey<DbLong>>>
      queuedDistributionKey;

  /** [queue id | continuation key] => persisted continuation command */
  private final ColumnFamily<DbCompositeKey<DbString, DbLong>, PersistedCommandDistribution>
      continuationCommandColumnFamily;

  private final DbLong continuationKey;
  private final DbCompositeKey<DbString, DbLong> continuationByQueueKey;

  public DbDistributionState(
      final ZeebeDb<ZbColumnFamilies> zeebeDb, final TransactionContext transactionContext) {
    distributionKey = new DbLong();
    final DbForeignKey<DbLong> fkDistribution =
        new DbForeignKey<>(distributionKey, ZbColumnFamilies.COMMAND_DISTRIBUTION_RECORD);
    commandDistributionRecordColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_RECORD,
            transactionContext,
            distributionKey,
            new PersistedCommandDistribution());

    partitionKey = new DbInt();
    distributionPartitionKey = new DbCompositeKey<>(fkDistribution, partitionKey);
    pendingDistributionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.PENDING_DISTRIBUTION,
            transactionContext,
            distributionPartitionKey,
            DbNil.INSTANCE);

    retriableDistributionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.RETRIABLE_DISTRIBUTION,
            transactionContext,
            distributionPartitionKey,
            DbNil.INSTANCE);

    triggerKey = new DbEnumValue<>(Trigger.class);
    distributionHookKey = new DbCompositeKey<>(fkDistribution, triggerKey);
    hooksColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_HOOKS,
            transactionContext,
            distributionHookKey,
            new PersistedDistributionHook());

    pendingCompletionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_PENDING_COMPLETION,
            transactionContext,
            distributionPartitionKey,
            DbNil.INSTANCE);

    deferralId = new DbString();
    deferralIdDistributionKey = new DbCompositeKey<>(deferralId, distributionKey);
    deferredByDeferralIdColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_DEFERRED_BY_DEFERRAL_ID,
            transactionContext,
            deferralIdDistributionKey,
            DbNil.INSTANCE);
    deferredByDistributionKeyColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_DEFERRED_BY_DISTRIBUTION_KEY,
            transactionContext,
            distributionKey,
            new DbString());

    referenceId = new DbString();
    referenceIdDistributionKey = new DbCompositeKey<>(referenceId, distributionKey);
    referencedByReferenceIdColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_REFERENCED_BY_REFERENCE_ID,
            transactionContext,
            referenceIdDistributionKey,
            DbNil.INSTANCE);
    referencedByDistributionKeyColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_REFERENCED_BY_DISTRIBUTION_KEY,
            transactionContext,
            distributionKey,
            new DbString());

    distributionMetadataColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.COMMAND_DISTRIBUTION_METADATA,
            transactionContext,
            distributionPartitionKey,
            new DistributionMetadata());

    queueId = new DbString();
    queuePerPartitionKey = new DbCompositeKey<>(queueId, partitionKey);
    queuedDistributionKey =
        new DbCompositeKey<>(queueId, new DbCompositeKey<>(partitionKey, fkDistribution));
    queuedCommandDistributionColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.QUEUED_DISTRIBUTION,
            transactionContext,
            queuedDistributionKey,
            DbNil.INSTANCE);

    continuationKey = new DbLong();
    continuationByQueueKey = new DbCompositeKey<>(queueId, continuationKey);
    continuationCommandColumnFamily =
        zeebeDb.createColumnFamily(
            ZbColumnFamilies.DISTRIBUTION_CONTINUATION,
            transactionContext,
            continuationByQueueKey,
            new PersistedCommandDistribution());
  }

  @Override
  public void addCommandDistribution(
      final long distributionKey, final CommandDistributionRecord commandDistributionRecord) {
    this.distributionKey.wrapLong(distributionKey);
    commandDistributionRecordColumnFamily.insert(
        this.distributionKey, new PersistedCommandDistribution().wrap(commandDistributionRecord));
  }

  @Override
  public void addHook(final long distributionKey, final CommandDistributionHook hook) {
    this.distributionKey.wrapLong(distributionKey);
    triggerKey.setValue(hook.getTrigger());
    hooksColumnFamily.insert(distributionHookKey, new PersistedDistributionHook().setHook(hook));
  }

  @Override
  public void removeHook(final long distributionKey, final Trigger trigger) {
    this.distributionKey.wrapLong(distributionKey);
    triggerKey.setValue(trigger);
    // most distributions have no hooks: a delete would still write a tombstone, so check first
    if (hooksColumnFamily.exists(distributionHookKey)) {
      hooksColumnFamily.deleteExisting(distributionHookKey);
    }
  }

  @Override
  public void removeCommandDistribution(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    commandDistributionRecordColumnFamily.deleteIfExists(this.distributionKey);
  }

  @Override
  public void addRetriableDistribution(final long distributionKey, final int partition) {
    addRetriableDistribution(distributionKey, partition, -1L);
  }

  @Override
  public void addRetriableDistribution(
      final long distributionKey, final int partition, final long startTime) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    retriableDistributionColumnFamily.insert(distributionPartitionKey, DbNil.INSTANCE);
    if (startTime > -1L) {
      distributionMetadataColumnFamily.insert(
          distributionPartitionKey, new DistributionMetadata().setStartTime(startTime));
    }
  }

  @Override
  public void removeRetriableDistribution(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    retriableDistributionColumnFamily.deleteExisting(distributionPartitionKey);
    distributionMetadataColumnFamily.deleteIfExists(distributionPartitionKey);
  }

  @Override
  public void addPendingDistribution(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    pendingDistributionColumnFamily.upsert(distributionPartitionKey, DbNil.INSTANCE);
  }

  @Override
  public void removePendingDistribution(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    pendingDistributionColumnFamily.deleteExisting(distributionPartitionKey);
  }

  @Override
  public void enqueueCommandDistribution(
      final String queue, final long distributionKey, final int partition) {
    queueId.wrapString(queue);
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    queuedCommandDistributionColumnFamily.insert(queuedDistributionKey, DbNil.INSTANCE);
  }

  @Override
  public void removeQueuedDistribution(
      final String queue, final int partition, final long distributionKey) {
    queueId.wrapString(queue);
    partitionKey.wrapInt(partition);
    this.distributionKey.wrapLong(distributionKey);
    queuedCommandDistributionColumnFamily.deleteExisting(queuedDistributionKey);
  }

  @Override
  public void addContinuationCommand(
      final long continuationKey, final CommandDistributionRecord record) {
    queueId.wrapString(record.getQueueId());
    this.continuationKey.wrapLong(continuationKey);

    continuationCommandColumnFamily.insert(
        continuationByQueueKey, new PersistedCommandDistribution().wrap(record));
  }

  @Override
  public void removeContinuationCommand(final long continuationKey, final String queue) {
    queueId.wrapString(queue);
    this.continuationKey.wrapLong(continuationKey);

    continuationCommandColumnFamily.deleteExisting(continuationByQueueKey);
  }

  @Override
  public boolean hasRetriableDistribution(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);

    final var hasRetriable = new MutableBoolean();
    retriableDistributionColumnFamily.whileEqualPrefix(
        this.distributionKey,
        ignored -> {
          hasRetriable.set(true);
          return false;
        });

    return hasRetriable.get();
  }

  @Override
  public boolean hasPendingDistribution(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);

    final var hasPending = new MutableBoolean();
    pendingDistributionColumnFamily.whileEqualPrefix(
        this.distributionKey,
        ignored -> {
          hasPending.set(true);
          return false;
        });

    return hasPending.get();
  }

  @Override
  public boolean hasRetriableDistribution(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    return retriableDistributionColumnFamily.exists(distributionPartitionKey);
  }

  @Override
  public boolean hasQueuedDistribution(
      final String queueId, final long distributionKey, final int partition) {
    this.queueId.wrapString(queueId);
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    return queuedCommandDistributionColumnFamily.exists(queuedDistributionKey);
  }

  @Override
  public boolean hasPendingDistribution(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    return pendingDistributionColumnFamily.exists(distributionPartitionKey);
  }

  @Override
  public boolean isFinished(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    return !commandDistributionRecordColumnFamily.exists(this.distributionKey);
  }

  @Override
  public CommandDistributionRecord getCommandDistributionRecord(
      final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);

    final var persistedDistribution =
        commandDistributionRecordColumnFamily.get(this.distributionKey);

    if (persistedDistribution == null) {
      return null;
    }

    return new CommandDistributionRecord()
        .setPartitionId(partition)
        .setQueueId(persistedDistribution.getQueueId().orElse(null))
        .setValueType(persistedDistribution.getValueType())
        .setIntent(persistedDistribution.getIntent())
        .setCommandValue(persistedDistribution.getCommandValue())
        .setAuthInfo(persistedDistribution.getAuthInfo());
  }

  @Override
  public Optional<DistributionMetadata> getDistributionMetadata(
      final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    return Optional.ofNullable(distributionMetadataColumnFamily.get(distributionPartitionKey))
        .map(metadata -> new DistributionMetadata().setStartTime(metadata.getStartTime()));
  }

  @Override
  public void foreachCommandDistribution(final CommandDistributionVisitor visitor) {
    commandDistributionRecordColumnFamily.whileTrue(
        (compositeKey, record) -> visitor.visit(distributionKey.getValue(), record));
  }

  @Override
  public void foreachRetriableDistribution(final PendingDistributionVisitor visitor) {
    final var lastDistributionKey = new MutableLong(0);
    final var lastPendingDistribution = new MutableReference<CommandDistributionRecord>();

    retriableDistributionColumnFamily.forEachKey(
        (compositeKey) -> {
          final var distributionKey = compositeKey.first().inner().getValue();
          final var partitionId = compositeKey.second().getValue();

          // we may encounter the same distribution key for several partitions, we can reuse it
          if (lastDistributionKey.value != distributionKey) {
            final var pendingDistribution =
                getCommandDistributionRecord(distributionKey, partitionId);
            if (pendingDistribution == null) {
              LOG.warn(
                  "Expected to find a pending distribution with key {} for a partition {}, but none found. The state is inconsistent",
                  distributionKey,
                  partitionId);
              // we ignore this currently
              return;
            }
            lastDistributionKey.set(distributionKey);
            lastPendingDistribution.set(pendingDistribution);
          }

          final var commandDistributionRecord = new CommandDistributionRecord();
          commandDistributionRecord.wrap(lastPendingDistribution.get()).setPartitionId(partitionId);
          visitor.visit(distributionKey, commandDistributionRecord);
        });
  }

  @Override
  public void foreachPendingDistribution(final PendingDistributionVisitor visitor) {
    final var lastDistributionKey = new MutableLong(0);
    final var lastCommandDistribution = new MutableReference<CommandDistributionRecord>();

    pendingDistributionColumnFamily.whileTrue(
        compositeKey -> {
          final var distributionKey = compositeKey.first().inner().getValue();
          final var partitionId = compositeKey.second().getValue();

          // we may encounter the same distribution key for several partitions, we can reuse it
          if (lastDistributionKey.value != distributionKey) {
            final var commandDistributionRecord =
                getCommandDistributionRecord(distributionKey, partitionId);
            if (commandDistributionRecord == null) {
              LOG.warn(
                  "Expected to find a command distribution with key {} for a partition {}, but none found. The state is inconsistent",
                  distributionKey,
                  partitionId);
              // we ignore this currently
              return true;
            }
            lastDistributionKey.set(distributionKey);
            lastCommandDistribution.set(commandDistributionRecord);
          }

          final var commandDistributionRecord = new CommandDistributionRecord();
          commandDistributionRecord.copyFrom(lastCommandDistribution.get());
          commandDistributionRecord.setPartitionId(partitionId);
          return visitor.visit(distributionKey, commandDistributionRecord);
        });
  }

  @Override
  public Optional<Long> getNextQueuedDistributionKey(final String queue, final int partition) {
    queueId.wrapString(queue);
    partitionKey.wrapInt(partition);
    final var nextDistributionKey = new MutableReference<Long>(null);
    queuedCommandDistributionColumnFamily.whileEqualPrefix(
        queuePerPartitionKey,
        key -> {
          nextDistributionKey.set(key.second().second().inner().getValue());
          return false;
        });
    return Optional.ofNullable(nextDistributionKey.get());
  }

  @Override
  public void addPendingCompletion(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    pendingCompletionColumnFamily.insert(distributionPartitionKey, DbNil.INSTANCE);
  }

  @Override
  public void removePendingCompletion(final long distributionKey, final int partition) {
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    pendingCompletionColumnFamily.deleteExisting(distributionPartitionKey);
  }

  @Override
  public void addDeferral(final long distributionKey, final DistributionReference deferral) {
    deferralId.wrapString(deferral.toId());
    this.distributionKey.wrapLong(distributionKey);
    deferredByDeferralIdColumnFamily.insert(deferralIdDistributionKey, DbNil.INSTANCE);
    deferredByDistributionKeyColumnFamily.insert(this.distributionKey, deferralId);
  }

  @Override
  public void removeDeferral(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    final var storedDeferralId = deferredByDistributionKeyColumnFamily.get(this.distributionKey);
    if (storedDeferralId == null) {
      return;
    }
    deferralId.wrapBuffer(storedDeferralId.getBuffer());
    deferredByDeferralIdColumnFamily.deleteExisting(deferralIdDistributionKey);
    deferredByDistributionKeyColumnFamily.deleteExisting(this.distributionKey);
  }

  @Override
  public void addReference(final long distributionKey, final DistributionReference reference) {
    referenceId.wrapString(reference.toId());
    this.distributionKey.wrapLong(distributionKey);
    referencedByReferenceIdColumnFamily.insert(referenceIdDistributionKey, DbNil.INSTANCE);
    referencedByDistributionKeyColumnFamily.insert(this.distributionKey, referenceId);
  }

  @Override
  public void removeCompletedDistribution(final long distributionKey) {
    removeHook(distributionKey, Trigger.ALL_COMPLETED);
    removeReference(distributionKey);
  }

  private void removeReference(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    // most distributions have no reference: a delete would still write a tombstone, so check first
    final var storedReferenceId = referencedByDistributionKeyColumnFamily.get(this.distributionKey);
    if (storedReferenceId == null) {
      return;
    }
    referenceId.wrapBuffer(storedReferenceId.getBuffer());
    referencedByReferenceIdColumnFamily.deleteExisting(referenceIdDistributionKey);
    referencedByDistributionKeyColumnFamily.deleteExisting(this.distributionKey);
  }

  @Override
  public Optional<Long> findIncompleteDistribution(final DistributionReference reference) {
    referenceId.wrapString(reference.toId());
    final var found = new MutableLong(-1);
    referencedByReferenceIdColumnFamily.whileEqualPrefix(
        referenceId,
        key -> {
          found.set(key.second().getValue());
          return false;
        });
    return found.get() < 0 ? Optional.empty() : Optional.of(found.get());
  }

  @Override
  public boolean hasPendingCompletion(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    final var hasPending = new MutableBoolean();
    pendingCompletionColumnFamily.whileEqualPrefix(
        this.distributionKey,
        ignored -> {
          hasPending.set(true);
          return false;
        });
    return hasPending.get();
  }

  @Override
  public boolean hasPendingPartition(final long distributionKey, final int partition) {
    if (hasPendingDistribution(distributionKey, partition)) {
      return true;
    }
    this.distributionKey.wrapLong(distributionKey);
    partitionKey.wrapInt(partition);
    return pendingCompletionColumnFamily.exists(distributionPartitionKey);
  }

  @Override
  public boolean hasDeferral(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    return deferredByDistributionKeyColumnFamily.exists(this.distributionKey);
  }

  @Override
  public Optional<String> getDeferralId(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);
    return Optional.ofNullable(deferredByDistributionKeyColumnFamily.get(this.distributionKey))
        .map(DbString::toString);
  }

  @Override
  public List<Long> getDeferredDistributionKeys(final DistributionReference deferral) {
    deferralId.wrapString(deferral.toId());
    final var distributionKeys = new ArrayList<Long>();
    deferredByDeferralIdColumnFamily.whileEqualPrefix(
        deferralId,
        key -> {
          distributionKeys.add(key.second().getValue());
        });
    return distributionKeys;
  }

  @Override
  public Optional<String> getQueueIdForDistribution(final long distributionKey) {
    this.distributionKey.wrapLong(distributionKey);

    return Optional.ofNullable(commandDistributionRecordColumnFamily.get(this.distributionKey))
        .flatMap(PersistedCommandDistribution::getQueueId);
  }

  @Override
  public Optional<CommandDistributionHook> getHook(
      final long distributionKey, final Trigger trigger) {
    this.distributionKey.wrapLong(distributionKey);
    triggerKey.setValue(trigger);
    return Optional.ofNullable(
            hooksColumnFamily.get(distributionHookKey, PersistedDistributionHook::new))
        .map(PersistedDistributionHook::getHook);
  }

  @Override
  public boolean hasQueuedDistributions(final String queue) {
    queueId.wrapString(queue);
    final var hasQueuedDistributions = new MutableBoolean();
    queuedCommandDistributionColumnFamily.whileEqualPrefix(
        queueId,
        key -> {
          hasQueuedDistributions.set(true);
          return false;
        });
    return hasQueuedDistributions.get();
  }

  @Override
  public void forEachContinuationCommand(
      final String queue, final ContinuationCommandVisitor consumer) {
    queueId.wrapString(queue);
    continuationCommandColumnFamily.whileEqualPrefix(
        queueId,
        key -> {
          final var continuationKey = key.second().getValue();
          consumer.visit(continuationKey);
          return true;
        });
  }

  @Override
  public CommandDistributionRecord getContinuationRecord(final String queue, final long key) {
    queueId.wrapString(queue);
    continuationKey.wrapLong(key);

    final var persistedCommandDistribution =
        continuationCommandColumnFamily.get(continuationByQueueKey);
    if (persistedCommandDistribution == null) {
      return null;
    }

    return new CommandDistributionRecord()
        .setQueueId(queue)
        .setValueType(persistedCommandDistribution.getValueType())
        .setIntent(persistedCommandDistribution.getIntent())
        .setCommandValue(persistedCommandDistribution.getCommandValue())
        .setAuthInfo(persistedCommandDistribution.getAuthInfo());
  }
}
