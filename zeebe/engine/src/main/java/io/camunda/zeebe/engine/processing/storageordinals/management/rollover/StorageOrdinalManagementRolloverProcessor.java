/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import static io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils.describeStorageOrdinal;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.storageordinals.StorageOrdinalUtils;
import io.camunda.zeebe.engine.processing.storageordinals.management.StorageOrdinalManagementBehaviours;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.state.storageordinal.PersistedManagementStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Processes a {@code ROLLOVER} command. The command names the storage ordinal that it replaces as
 * the active one of its scope, or {@code -1} if the scope must have none. If the state does not
 * match, the command is stale and it is rejected. If it matches, the processor writes a {@code
 * CLOSED} event for the replaced storage ordinal, if there is one, and then a {@code ROLLED_OVER}
 * event for the new one. Thus the close and the rollover are one step.
 *
 * <p>A storage ordinal is one storage location, so only one scope can have it as its active storage
 * ordinal. The new storage ordinal can still be active in another scope, for example when a change
 * of the configuration between two starts moved it from the pool of one strategy to the pool of
 * another. Then the processor also writes a {@code CLOSED} event for it in that scope, before the
 * {@code ROLLED_OVER} event. Thus that scope gives the storage ordinal up in the same step, and its
 * active pointer does not stay on a record that now belongs to the scope of the command.
 *
 * <p>A command for a new storage ordinal that is not greater than 0 is rejected before the state is
 * read. The management does not issue these values: 0 is the main index and {@code -1} is the value
 * for no storage ordinal. Thus such a value cannot become the active storage ordinal of a scope.
 */
@ExcludeAuthorizationCheck
public final class StorageOrdinalManagementRolloverProcessor
    implements TypedRecordProcessor<StorageOrdinalManagementRecord> {

  private final StorageOrdinalManagementBehaviours managementBehaviours;
  private final TypedRejectionWriter rejectionWriter;
  private final StateWriter stateWriter;
  private final KeyGenerator keyGenerator;

  public StorageOrdinalManagementRolloverProcessor(
      final StorageOrdinalManagementBehaviours managementBehaviours,
      final Writers writers,
      final KeyGenerator keyGenerator) {
    this.managementBehaviours = managementBehaviours;
    rejectionWriter = writers.rejection();
    stateWriter = writers.state();
    this.keyGenerator = keyGenerator;
  }

  @Override
  public void processRecord(final TypedRecord<StorageOrdinalManagementRecord> command) {
    final StorageOrdinalManagementRecord ordinalRecord = command.getValue();
    final List<StorageOrdinalManagementRecord> pendingCloseRecords = new ArrayList<>();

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
        managementBehaviours
            .maybeActiveStorageOrdinalByStrategyScope(ordinalRecord.getIssuedByStrategyScope())
            .orElse(StorageOrdinalUtils.NO_STORAGE_ORDINAL);

    if (activeOrdinal != expectedActiveOrdinal) {
      // another command changed the active storage ordinal of the scope after the scheduler read
      // it, for example an earlier command for the same rollover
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

    if (expectedActiveOrdinal != StorageOrdinalUtils.NO_STORAGE_ORDINAL) {
      final Optional<PersistedManagementStorageOrdinal> maybeActiveStorageOrdinal =
          managementBehaviours.maybeGetStorageOrdinalRecord(activeOrdinal);

      if (maybeActiveStorageOrdinal.isEmpty()) {
        rejectionWriter.appendRejection(
            command,
            RejectionType.INVALID_STATE,
            "Expected to find the replaced storage ordinal %d in the state, but it is not"
                .formatted(activeOrdinal));
        return;
      }

      final PersistedManagementStorageOrdinal persistedActiveStorageOrdinal =
          maybeActiveStorageOrdinal.get();
      if (!StorageOrdinalStatus.ACTIVE.equals(persistedActiveStorageOrdinal.getStatus())) {
        rejectionWriter.appendRejection(
            command,
            RejectionType.INVALID_STATE,
            "Expected the replaced storage ordinal %d to have the status ACTIVE, but it is %s"
                .formatted(activeOrdinal, persistedActiveStorageOrdinal.getStatus()));
        return;
      }

      pendingCloseRecords.add(closeForRollover(persistedActiveStorageOrdinal, ordinalRecord));
    }

    // The new storage ordinal can be in the state already as the active storage ordinal of another
    // scope. This applies mainly to strategies that use the reserved range, because their storage
    // ordinals come from a configured pool. The validation of the configuration can prevent two
    // strategies with the same storage ordinal, but it checks only one configuration. It cannot
    // see a change between two starts, where strategy A had the storage ordinal before the restart
    // and strategy B has it after. A storage ordinal must not be active in two scopes at the same
    // time, so this removes the active status from the other scope in this step.
    final Optional<PersistedManagementStorageOrdinal> maybeExistingNewOrdinal =
        managementBehaviours.maybeGetStorageOrdinalRecord(newOrdinal);
    maybeExistingNewOrdinal.ifPresent(
        existingNewOrdinal -> {
          if (StorageOrdinalStatus.ACTIVE.equals(existingNewOrdinal.getStatus())
              && !existingNewOrdinal
                  .getIssuedByStrategyScope()
                  .equals(ordinalRecord.getIssuedByStrategyScope())) {
            pendingCloseRecords.add(closeForRollover(existingNewOrdinal, ordinalRecord));
          }
        });

    // one key for all events, generated after the checks so that a rejection uses no key
    final long key = keyGenerator.nextKey();

    pendingCloseRecords.forEach(
        pendingCloseRecord ->
            stateWriter.appendFollowUpEvent(
                key, StorageOrdinalManagementIntent.CLOSED, pendingCloseRecord));

    stateWriter.appendFollowUpEvent(key, StorageOrdinalManagementIntent.ROLLED_OVER, ordinalRecord);
  }

  /**
   * Returns the closed record of a stored storage ordinal that the rollover of the command closes.
   * The close has the transition time of the command and not the time at which the command is
   * processed. This means that the close and the rollover have one time, and a storage ordinal that
   * moves to another scope is not active again at a time before it is closed.
   */
  private StorageOrdinalManagementRecord closeForRollover(
      final PersistedManagementStorageOrdinal storedOrdinal,
      final StorageOrdinalManagementRecord rolloverRecord) {
    return managementBehaviours
        .closeOrdinal(
            managementBehaviours.wrap(storedOrdinal), rolloverRecord.getIssuedByStrategy())
        .setTransitionedAt(rolloverRecord.getTransitionedAt());
  }
}
