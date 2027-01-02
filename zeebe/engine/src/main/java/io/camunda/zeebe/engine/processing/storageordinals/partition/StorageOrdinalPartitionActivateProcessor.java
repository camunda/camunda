/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.partition;

import static io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils.describeStorageOrdinal;

import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.storageordinal.PersistedPartitionStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalPartitionRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalPartitionIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.slf4j.Logger;

/**
 * Processes an {@code ACTIVATE} command, which makes a storage ordinal the active one of its scope
 * on this partition. The command names the storage ordinal that it replaces as the active one of
 * its scope, or {@code -1} if the scope must have none. If the scope has another active storage
 * ordinal, the command is stale or redundant and it is rejected. If it matches, the processor
 * writes a {@code CLOSED} event for the replaced storage ordinal, if there is one, and then an
 * {@code ACTIVATED} event for the new one. Thus the close and the activation are one step.
 *
 * <p>This is the same sequence as the management partition has for a {@code ROLLOVER} command, with
 * two differences. They make this partition follow the management partition where a rejection would
 * have no use, because a partition gets a command only once:
 *
 * <ul>
 *   <li>If the scope has no active storage ordinal on this partition, the command is accepted also
 *       when it names a replaced storage ordinal, and the processor writes only the {@code
 *       ACTIVATED} event. All partitions get the same command, and a partition can be without the
 *       replaced storage ordinal, for example a partition that was added later.
 *   <li>If the active pointer of the scope is on the replaced storage ordinal, but its record is
 *       not in the state or is not active, the state is damaged. The processor then logs a warning
 *       and writes only the {@code ACTIVATED} event, which moves the pointer to the new storage
 *       ordinal.
 * </ul>
 *
 * <p>A storage ordinal is one storage location, so only one scope can have it as its active storage
 * ordinal. The new storage ordinal can still be active in another scope on this partition, for
 * example when a change of the configuration between two starts moved it from the pool of one
 * strategy to the pool of another. Then the processor also writes a {@code CLOSED} event for it in
 * that scope, before the {@code ACTIVATED} event.
 *
 * <p>A command for a new storage ordinal that is not greater than 0 is rejected before the state is
 * read. The management does not issue these values: 0 is the main index and {@code -1} is the value
 * for no storage ordinal.
 */
@ExcludeAuthorizationCheck
public final class StorageOrdinalPartitionActivateProcessor
    implements TypedRecordProcessor<StorageOrdinalPartitionRecord> {

  private static final Logger LOGGER = Loggers.ENGINE_PROCESSING_LOGGER;

  private final StorageOrdinalPartitionBehaviours partitionBehaviours;
  private final TypedRejectionWriter rejectionWriter;
  private final StateWriter stateWriter;

  public StorageOrdinalPartitionActivateProcessor(
      final StorageOrdinalPartitionBehaviours partitionBehaviours, final Writers writers) {
    this.partitionBehaviours = partitionBehaviours;
    rejectionWriter = writers.rejection();
    stateWriter = writers.state();
  }

  @Override
  public void processRecord(final TypedRecord<StorageOrdinalPartitionRecord> command) {
    final StorageOrdinalPartitionRecord ordinalRecord = command.getValue();
    final List<StorageOrdinalPartitionRecord> pendingCloseRecords = new ArrayList<>();

    final int newOrdinal = ordinalRecord.getStorageOrdinal();
    if (newOrdinal < StorageOrdinalUtils.MIN_RESERVED_STORAGE_ORDINAL) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_ARGUMENT,
          "Expected the new storage ordinal to be greater than 0, but it is %d"
              .formatted(newOrdinal));
      return;
    }

    final int expectedActiveOrdinal = ordinalRecord.getReplacedStorageOrdinal();
    final int activeOrdinal =
        partitionBehaviours
            .maybeActiveStorageOrdinalByStrategyScope(ordinalRecord.getIssuedByStrategyScope())
            .orElse(StorageOrdinalUtils.NO_STORAGE_ORDINAL);

    // A scope without an active storage ordinal is accepted for each command, because this
    // partition can be without the replaced storage ordinal, for example a partition that was
    // added later.
    if (activeOrdinal != StorageOrdinalUtils.NO_STORAGE_ORDINAL
        && activeOrdinal != expectedActiveOrdinal) {
      // another command changed the active storage ordinal of the scope, for example an earlier
      // command for the same activation
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          "Expected the active storage ordinal of scope '%s' to be %s, but it is %s"
              .formatted(
                  ordinalRecord.getIssuedByStrategyScope(),
                  describeStorageOrdinal(expectedActiveOrdinal),
                  describeStorageOrdinal(activeOrdinal)));
      return;
    }

    if (activeOrdinal != StorageOrdinalUtils.NO_STORAGE_ORDINAL) {
      final Optional<PersistedPartitionStorageOrdinal> maybeActiveStorageOrdinal =
          partitionBehaviours.maybeGetStorageOrdinalRecord(activeOrdinal);

      // The active pointer of the scope is on the replaced storage ordinal and its record must be
      // in the state with the status ACTIVE, so we should close it beforehand.
      // If it is not, the state is damaged. The management partition rejects its command in this
      // case, but it makes a new command at its next run and recover from the failure. However,
      // the partition processor gets a command only once, so a rejection would keep the partition
      // pointer on an older & replaced storage ordinal and never recover (each later commands
      // to activate the ordinal would be rejected too). The partition logs a warning and
      // continues with the activation to move the pointer to the new storage ordinal, but writes
      // no CLOSED event.
      maybeActiveStorageOrdinal
          .filter(
              persistedActiveStorageOrdinal ->
                  StorageOrdinalStatus.ACTIVE.equals(persistedActiveStorageOrdinal.getStatus()))
          .ifPresentOrElse(
              persistedActiveStorageOrdinal ->
                  pendingCloseRecords.add(
                      closeForActivation(persistedActiveStorageOrdinal, ordinalRecord)),
              () ->
                  LOGGER.warn(
                      "Expected the replaced storage ordinal {} of scope '{}' to be in the state "
                          + "with the status ACTIVE, but it is not. Storage ordinal {} becomes "
                          + "active without a close of the replaced one.",
                      activeOrdinal,
                      ordinalRecord.getIssuedByStrategyScope(),
                      newOrdinal));
    }

    // The new storage ordinal can be in the state already as the active storage ordinal of another
    // scope. A storage ordinal must not be active in two scopes at the same time, so this removes
    // the active status from the other scope in this step.
    final Optional<PersistedPartitionStorageOrdinal> maybeExistingNewOrdinal =
        partitionBehaviours.maybeGetStorageOrdinalRecord(newOrdinal);
    maybeExistingNewOrdinal.ifPresent(
        existingNewOrdinal -> {
          if (StorageOrdinalStatus.ACTIVE.equals(existingNewOrdinal.getStatus())
              && !existingNewOrdinal
                  .getIssuedByStrategyScope()
                  .equals(ordinalRecord.getIssuedByStrategyScope())) {
            pendingCloseRecords.add(closeForActivation(existingNewOrdinal, ordinalRecord));
          }
        });

    // one key for all events, which is the key that the management partition gave to the command
    final long key = command.getKey();

    pendingCloseRecords.forEach(
        pendingCloseRecord ->
            stateWriter.appendFollowUpEvent(
                key, StorageOrdinalPartitionIntent.CLOSED, pendingCloseRecord));

    stateWriter.appendFollowUpEvent(
        key,
        StorageOrdinalPartitionIntent.ACTIVATED,
        partitionBehaviours.activateOrdinal(ordinalRecord));
  }

  /**
   * Returns the closed record of a stored storage ordinal that the activation of the command
   * closes. The close has the transition time of the command and not the time at which the command
   * is processed. This means that the close and the activation have one time, and a storage ordinal
   * that moves to another scope is not active again at a time before it is closed.
   */
  private StorageOrdinalPartitionRecord closeForActivation(
      final PersistedPartitionStorageOrdinal storedOrdinal,
      final StorageOrdinalPartitionRecord activateRecord) {
    return partitionBehaviours.closeOrdinal(storedOrdinal, activateRecord.getTransitionedAt());
  }
}
