/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.storageordinals.management.rollover;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.protocol.impl.record.value.storageordinal.StorageOrdinalRecord;
import io.camunda.zeebe.protocol.record.intent.StorageOrdinalManagementIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

/**
 * Processes a {@code CLOSE_ORDINAL} command. It writes an {@code ORDINAL_CLOSED} event with the
 * storage ordinal of the command.
 */
@ExcludeAuthorizationCheck
public final class StorageOrdinalClosingProcessor
    implements TypedRecordProcessor<StorageOrdinalRecord> {

  private final StateWriter stateWriter;
  private final KeyGenerator keyGenerator;

  public StorageOrdinalClosingProcessor(final Writers writers, final KeyGenerator keyGenerator) {
    stateWriter = writers.state();
    this.keyGenerator = keyGenerator;
  }

  @Override
  public void processRecord(final TypedRecord<StorageOrdinalRecord> command) {
    final long key = keyGenerator.nextKey();

    // TODO: @yohanfernando >> validate the command against the state before the event is written.
    //  A stale or repeated close can overwrite an ordinal that was issued again in the meantime,
    //  and a close of an unknown ordinal stores a new CLOSED entry. Reject those commands
    stateWriter.appendFollowUpEvent(
        key, StorageOrdinalManagementIntent.ORDINAL_CLOSED, command.getValue());

    // TODO: @yohanfernando >> enable redistribution of storage ordinals after rollover
    //    commandDistributionBehavior
    //        .withKey(key)
    //        .inQueue(DistributionQueue.STORAGE_ORDINAL)
    //        .distribute(
    //            ValueType.STORAGE_ORDINAL,
    //            StorageOrdinalIntent.CLOSE_ORDINAL,
    //            command.getValue(),
    //            command.getAuthInfo());
  }
}
