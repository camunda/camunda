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
import io.camunda.zeebe.engine.state.storageordinal.PersistedStorageOrdinal;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalManagementRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalStatus;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import java.util.Optional;

/**
 * Processes a {@code ROLLOVER} command. The command names the storage ordinal that it replaces as
 * the active one of its scope, or {@code -1} if the scope must have none. If the state does not
 * match, the command is stale and it is rejected. If it matches, the processor writes a {@code
 * CLOSED} event for the replaced storage ordinal, if there is one, and then a {@code ROLLED_OVER}
 * event for the new one. Thus the close and the rollover are one step.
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
    StorageOrdinalManagementRecord closeReplacedRecord = null;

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
      final Optional<PersistedStorageOrdinal> maybeActiveStorageOrdinal =
          managementBehaviours.maybeGetStorageOrdinalRecord(activeOrdinal);

      if (maybeActiveStorageOrdinal.isEmpty()) {
        rejectionWriter.appendRejection(
            command,
            RejectionType.INVALID_STATE,
            "Expected to find the replaced storage ordinal %d in the state, but it is not"
                .formatted(activeOrdinal));
        return;
      }

      final PersistedStorageOrdinal persistedActiveStorageOrdinal = maybeActiveStorageOrdinal.get();
      if (!StorageOrdinalStatus.ACTIVE.equals(persistedActiveStorageOrdinal.getStatus())) {
        rejectionWriter.appendRejection(
            command,
            RejectionType.INVALID_STATE,
            "Expected the replaced storage ordinal %d to have the status ACTIVE, but it is %s"
                .formatted(activeOrdinal, persistedActiveStorageOrdinal.getStatus()));
        return;
      }

      closeReplacedRecord =
          managementBehaviours.closeOrdinal(
              managementBehaviours.wrap(persistedActiveStorageOrdinal),
              ordinalRecord.getIssuedByStrategy());
    }

    // one key for both events, generated after the checks so that a rejection uses no key
    final long key = keyGenerator.nextKey();

    if (closeReplacedRecord != null) {
      stateWriter.appendFollowUpEvent(
          key, StorageOrdinalManagementIntent.CLOSED, closeReplacedRecord);
    }

    stateWriter.appendFollowUpEvent(key, StorageOrdinalManagementIntent.ROLLED_OVER, ordinalRecord);
  }
}
