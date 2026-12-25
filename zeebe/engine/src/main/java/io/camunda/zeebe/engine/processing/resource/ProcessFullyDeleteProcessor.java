/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.resource;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.historydeletion.HistoryDeletionBehavior;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

/**
 * Marks a process definition gone cluster-wide ({@link ProcessIntent#FULLY_DELETED}) once its
 * deletion completed on every partition, deleting its history first if the deletion asked for it.
 * The deletion's distribution writes {@link ProcessIntent#FULLY_DELETE} exactly once, when it
 * completes.
 */
@ExcludeAuthorizationCheck
public final class ProcessFullyDeleteProcessor implements TypedRecordProcessor<ProcessRecord> {

  private final StateWriter stateWriter;
  private final HistoryDeletionBehavior historyDeletionBehavior;

  public ProcessFullyDeleteProcessor(final Writers writers, final KeyGenerator keyGenerator) {
    stateWriter = writers.state();
    historyDeletionBehavior = new HistoryDeletionBehavior(keyGenerator, writers.command());
  }

  @Override
  public void processRecord(final TypedRecord<ProcessRecord> command) {
    final var process = command.getValue();
    if (process.isDeleteHistory()) {
      historyDeletionBehavior.deleteProcessInstanceHistory(process.getProcessDefinitionKey());
    }
    stateWriter.appendFollowUpEvent(command.getKey(), ProcessIntent.FULLY_DELETED, process);
  }
}
