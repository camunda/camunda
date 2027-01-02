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
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Processes a {@code CLOSE} command. The command is accepted only if its storage ordinal is the
 * active one of its scope, is in the state, and has the status {@code ACTIVE}. Then the processor
 * writes a {@code CLOSED} event with the stored storage ordinal, and with the transition time and
 * the closing strategy of the command. In all other cases the command is stale or wrong, and it is
 * rejected.
 *
 * <p>A command for a storage ordinal that is not greater than 0 is rejected before the state is
 * read. The management does not issue these values: 0 is the main index and {@code -1} is the value
 * for no storage ordinal.
 */
@ExcludeAuthorizationCheck
public final class StorageOrdinalManagementCloseProcessor
    implements TypedRecordProcessor<StorageOrdinalManagementRecord> {

  private final StorageOrdinalManagementBehaviours managementBehaviours;
  private final TypedRejectionWriter rejectionWriter;
  private final StateWriter stateWriter;
  private final KeyGenerator keyGenerator;

  public StorageOrdinalManagementCloseProcessor(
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
    final StorageOrdinalManagementRecord pendingCloseStorageOrdinalRecord = command.getValue();

    final int pendingCloseOrdinal = pendingCloseStorageOrdinalRecord.getStorageOrdinal();

    if (pendingCloseOrdinal < StorageOrdinalUtils.MIN_RESERVED_STORAGE_ORDINAL) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_ARGUMENT,
          "Expected the storage ordinal to close to be greater than 0, but it is %d"
              .formatted(pendingCloseOrdinal));
      return;
    }

    final OptionalInt maybeActiveOrdinal =
        managementBehaviours.maybeActiveStorageOrdinalByStrategyScope(
            pendingCloseStorageOrdinalRecord.getIssuedByStrategyScope());

    if (maybeActiveOrdinal.isEmpty() || maybeActiveOrdinal.getAsInt() != pendingCloseOrdinal) {
      // the storage ordinal is not active for its scope anymore, for example an earlier close or
      // a rollover replaced it, or it was never active
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          "Expected the active storage ordinal of scope '%s' to be %d, but it is %s"
              .formatted(
                  pendingCloseStorageOrdinalRecord.getIssuedByStrategyScope(),
                  pendingCloseOrdinal,
                  describeStorageOrdinal(
                      maybeActiveOrdinal.orElse(StorageOrdinalUtils.NO_STORAGE_ORDINAL))));
      return;
    }

    final Optional<PersistedManagementStorageOrdinal> maybeActiveStorageOrdinal =
        managementBehaviours.maybeGetStorageOrdinalRecord(pendingCloseOrdinal);

    if (maybeActiveStorageOrdinal.isEmpty()) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          "Expected to find the storage ordinal %d in the state, but it is not"
              .formatted(pendingCloseOrdinal));
      return;
    }

    final PersistedManagementStorageOrdinal persistedActiveStorageOrdinal =
        maybeActiveStorageOrdinal.get();
    if (!StorageOrdinalStatus.ACTIVE.equals(persistedActiveStorageOrdinal.getStatus())) {
      rejectionWriter.appendRejection(
          command,
          RejectionType.INVALID_STATE,
          "Expected the storage ordinal %d to have the status ACTIVE, but it is %s"
              .formatted(pendingCloseOrdinal, persistedActiveStorageOrdinal.getStatus()));
      return;
    }

    // the event takes the storage ordinal from the state, and only the data of the close from the
    // command, so that a command cannot change the other stored values
    final StorageOrdinalManagementRecord closingStorageOrdinal =
        managementBehaviours
            .wrap(persistedActiveStorageOrdinal)
            .setStatus(StorageOrdinalStatus.CLOSED)
            .setTransitionedAt(pendingCloseStorageOrdinalRecord.getTransitionedAt())
            .setClosedByStrategy(pendingCloseStorageOrdinalRecord.getClosedByStrategy());

    stateWriter.appendFollowUpEvent(
        keyGenerator.nextKey(), StorageOrdinalManagementIntent.CLOSED, closingStorageOrdinal);
  }
}
