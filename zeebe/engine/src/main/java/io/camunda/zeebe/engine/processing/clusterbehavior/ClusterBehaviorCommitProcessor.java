/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.clusterbehavior;

import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;

/**
 * Commits the cluster behavior of the command: it trusts the command and writes the {@link
 * ClusterBehaviorIntent#COMMITTED} event with the record as received.
 *
 * <p>Whether and when to commit is decided before the command is written, by what generates it. The
 * processor does not validate, reject, respond, distribute or check authorization: the commit is an
 * internal command, not a user command. It passes the record on whole, so properties that a newer
 * binary added to it are kept.
 */
@ExcludeAuthorizationCheck
public final class ClusterBehaviorCommitProcessor
    implements TypedRecordProcessor<ClusterBehaviorRecord> {

  private final StateWriter stateWriter;
  private final KeyGenerator keyGenerator;

  public ClusterBehaviorCommitProcessor(final Writers writers, final KeyGenerator keyGenerator) {
    stateWriter = writers.state();
    this.keyGenerator = keyGenerator;
  }

  @Override
  public void processRecord(final TypedRecord<ClusterBehaviorRecord> command) {
    stateWriter.appendFollowUpEvent(
        keyGenerator.nextKey(), ClusterBehaviorIntent.COMMITTED, command.getValue());
  }
}
