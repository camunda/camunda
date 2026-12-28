/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.processing;

import static io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord.NOT_CONTIGUOUS;
import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;
import static java.util.Objects.requireNonNull;

import io.atomix.cluster.BrokerMemberId;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.maintenance.BackupCatalog;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Entry;
import io.camunda.zeebe.backup.maintenance.BackupCatalog.Projection;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;

/**
 * One uninterrupted history. Keep pending attempts out of CHECKPOINTS: range maintenance must only
 * see markers and confirmed backups. IDs increase with CREATE positions, so a confirmation retires
 * a prefix of attempts, never a later overlapping one.
 */
final class DbBackupCatalog {
  private final DbString root = key("backupCatalog");
  private final DbString pending = key("backupCatalogPending");
  private final DbString live = key("backupCatalogLive");
  private final DbCompositeKey<DbString, DbLong> last = key(key("backupCatalogLast"), 0);
  private final ColumnFamily<DbString, HeadValue> heads;
  private final ColumnFamily<DbCompositeKey<DbString, DbLong>, PendingValue> attempts;
  private final ColumnFamily<DbCompositeKey<DbString, DbLong>, EntryValue> entries;

  DbBackupCatalog(final ZeebeDb<ZbColumnFamilies> db, final TransactionContext context) {
    heads =
        db.createColumnFamily(ZbColumnFamilies.DEFAULT, context, new DbString(), new HeadValue());
    attempts =
        db.createColumnFamily(
            ZbColumnFamilies.DEFAULT, context, key(new DbString(), 0), new PendingValue());
    entries =
        db.createColumnFamily(
            ZbColumnFamilies.DEFAULT, context, key(new DbString(), 0), new EntryValue());
  }

  void open(
      final LogId logId,
      final UUID history,
      final CheckpointRecord checkpoint,
      final long predecessor) {
    final var head = heads.get(root);
    if (head == null) {
      heads.insert(root, new HeadValue(new BackupCatalog(logId, history)));
    } else if (!logId.equals(head.logId()) || !history.equals(head.history())) {
      throw new IllegalArgumentException(
          "Backup %d: CREATE does not match catalog log or history"
              .formatted(checkpoint.getCheckpointId()));
    }
    final var attempt = new PendingValue();
    attempt.checkpoint.getValue().copyFrom(checkpoint);
    attempt.predecessor.setValue(predecessor);
    attempts.insert(key(pending, checkpoint.getCheckpointId()), attempt);
  }

  private PendingValue requirePending(final long id, final long position) {
    final var attempt = attempts.get(key(pending, id), PendingValue::new);
    if (attempt == null) {
      throw new IllegalArgumentException(
          "Backup %d: no pending CREATE at %d".formatted(id, position));
    }
    final var expected = attempt.checkpoint.getValue().getCheckpointPosition();
    if (expected != position) {
      throw new IllegalArgumentException(
          "Backup %d: checkpointPosition %d does not match pending CREATE at %d"
              .formatted(id, position, expected));
    }
    return attempt;
  }

  void cancel(final long id, final long position) {
    requirePending(id, position);
    attempts.deleteExisting(key(pending, id));
  }

  BackupCatalog head() {
    final var head = heads.get(root);
    if (head == null) {
      throw new IllegalArgumentException("No backup catalog created");
    }
    final var logId = head.logId();
    final var history = head.history();
    final var revision = head.revision.getValue();
    final var latest =
        revision == 0
            ? null
            : requireNonNull(entries.get(last), "Missing last confirmation").entry(logId, history);
    return new BackupCatalog(logId, history, revision, latest);
  }

  CheckpointRecord confirm(final Entry entry, final long contiguousWithBackupPosition) {
    final var id = entry.id().checkpointId();
    final var descriptor = entry.descriptor();
    final var attempt = requirePending(id, descriptor.checkpointPosition());
    final var next = head().confirm(entry);
    final var checkpoint = attempt.confirmation(descriptor, contiguousWithBackupPosition);
    final var value = new EntryValue(entry, checkpoint);
    entries.insert(key(live, id), value);
    entries.upsert(last, value);
    heads.update(root, new HeadValue(next));
    attempts.whileEqualPrefix(
        pending,
        key -> {
          if (key.second().getValue() > id) {
            return false;
          }
          attempts.deleteExisting(key);
          return true;
        });
    return checkpoint;
  }

  void delete(final long position, final long id) {
    final var backup = key(live, id);
    final var next = head().delete(position, id, entries.exists(backup));
    entries.deleteExisting(backup);
    heads.update(root, new HeadValue(next));
  }

  Projection projection() {
    final var catalog = head();
    final var backups = new ArrayList<Entry>();
    entries.whileEqualPrefix(
        live,
        (key, value) -> {
          backups.add(value.entry(catalog.logId(), catalog.history()));
        });
    return catalog.projection(backups);
  }

  private static DbString key(final String name) {
    final var key = new DbString();
    key.wrapString(name);
    return key;
  }

  private static DbCompositeKey<DbString, DbLong> key(final DbString prefix, final long id) {
    final var key = new DbLong();
    key.wrapLong(id);
    return new DbCompositeKey<>(prefix, key);
  }

  private static final class PendingValue extends UnpackedObject implements DbValue {
    final ObjectProperty<CheckpointRecord> checkpoint =
        new ObjectProperty<>("create", new CheckpointRecord());
    final LongProperty predecessor = new LongProperty("previousBackupPosition");

    PendingValue() {
      super(2);
      declareProperty(checkpoint).declareProperty(predecessor);
    }

    CheckpointRecord confirmation(final BackupDescriptorImpl descriptor, final long verified) {
      final var pending = checkpoint.getValue();
      final var previous = predecessor.getValue();
      requireMatch("checkpointType", pending.getCheckpointType(), descriptor.checkpointType());
      requireMatch(
          "numberOfPartitions", pending.getNumberOfPartitions(), descriptor.numberOfPartitions());
      requireMatch(
          "checkpointTimestamp",
          Instant.ofEpochMilli(pending.getCheckpointTimestamp()),
          descriptor.checkpointTimestamp());
      if (verified < NOT_CONTIGUOUS || (verified > NOT_CONTIGUOUS && verified != previous)) {
        throw new IllegalArgumentException(
            "Backup %d: continuity position %d not verified against CREATE predecessor %d"
                .formatted(pending.getCheckpointId(), verified, previous));
      }
      return pending
          .setFirstLogPosition(descriptor.firstLogPosition().orElseThrow())
          .setSnapshotId(descriptor.snapshotId().orElse(""))
          .setContiguousWithBackupPosition(verified);
    }

    private void requireMatch(final String field, final Object expected, final Object actual) {
      if (!expected.equals(actual)) {
        throw new IllegalArgumentException(
            "Backup %d: %s %s does not match CREATE value %s"
                .formatted(checkpoint.getValue().getCheckpointId(), field, actual, expected));
      }
    }
  }

  private static final class HeadValue extends UnpackedObject implements DbValue {
    private final StringProperty cluster = new StringProperty("cluster");
    private final StringProperty tenant = new StringProperty("tenant");
    private final IntegerProperty partition = new IntegerProperty("partition");
    private final StringProperty history = new StringProperty("history");
    private final LongProperty revision = new LongProperty("revision");

    HeadValue() {
      super(5);
      declareProperty(cluster)
          .declareProperty(tenant)
          .declareProperty(partition)
          .declareProperty(history)
          .declareProperty(revision);
    }

    HeadValue(final BackupCatalog catalog) {
      this();
      cluster.setValue(catalog.logId().clusterId());
      tenant.setValue(catalog.logId().tenantId());
      partition.setValue(catalog.logId().partitionId());
      history.setValue(catalog.history().toString());
      revision.setValue(catalog.revision());
    }

    LogId logId() {
      return new LogId(
          bufferAsString(cluster.getValue()),
          bufferAsString(tenant.getValue()),
          partition.getValue());
    }

    UUID history() {
      return UUID.fromString(bufferAsString(history.getValue()));
    }
  }

  private static final class EntryValue extends UnpackedObject implements DbValue {
    private final ObjectProperty<CheckpointRecord> checkpoint =
        new ObjectProperty<>("checkpoint", new CheckpointRecord());
    private final StringProperty broker = new StringProperty("broker");
    private final StringProperty version = new StringProperty("brokerVersion");
    private final LongProperty position = new LongProperty("confirmationPosition");
    private final LongProperty index = new LongProperty("snapshotIndex");
    private final LongProperty end = new LongProperty("requiredSegmentEnd");

    EntryValue() {
      super(6);
      declareProperty(checkpoint)
          .declareProperty(broker)
          .declareProperty(version)
          .declareProperty(position)
          .declareProperty(index)
          .declareProperty(end);
    }

    EntryValue(final Entry entry, final CheckpointRecord record) {
      this();
      checkpoint.getValue().copyFrom(record);
      broker.setValue(entry.id().brokerId().id());
      version.setValue(entry.descriptor().brokerVersion());
      position.setValue(entry.position());
      index.setValue(entry.snapshotIndex());
      end.setValue(entry.requiredSegmentEnd());
    }

    Entry entry(final LogId logId, final UUID history) {
      final var member = BrokerMemberId.from(bufferAsString(broker.getValue()));
      final var record = checkpoint.getValue();
      final var id =
          new BackupIdentifierImpl(
              member.nodeIdx(), member.zone(), logId.partitionId(), record.getCheckpointId());
      final var descriptor =
          new BackupDescriptorImpl(
              Optional.of(record.getSnapshotId()).filter(s -> !s.isEmpty()),
              OptionalLong.of(record.getFirstLogPosition()),
              record.getCheckpointPosition(),
              record.getNumberOfPartitions(),
              bufferAsString(version.getValue()),
              Instant.ofEpochMilli(record.getCheckpointTimestamp()),
              record.getCheckpointType(),
              Optional.of(history),
              Optional.of(logId.clusterId()),
              Optional.of(logId.tenantId()));
      return new Entry(position.getValue(), id, descriptor, index.getValue(), end.getValue());
    }
  }
}
