/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.util.client;

import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.protocol.impl.record.value.clusterbehavior.ClusterBehaviorRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ClusterBehaviorIntent;
import io.camunda.zeebe.protocol.record.value.ClusterBehaviorRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.function.Function;

public final class ClusterBehaviorClient {

  private static final Function<Long, Record<ClusterBehaviorRecordValue>> SUCCESS_EXPECTATION =
      (sourceRecordPosition) ->
          RecordingExporter.clusterBehaviorRecords(ClusterBehaviorIntent.COMMITTED)
              .withSourceRecordPosition(sourceRecordPosition)
              .getFirst();

  private final CommandWriter writer;
  private final ClusterBehaviorRecord clusterBehaviorRecord = new ClusterBehaviorRecord();

  public ClusterBehaviorClient(final CommandWriter writer) {
    this.writer = writer;
  }

  public ClusterBehaviorClient withClusterBehavior(final ClusterBehavior clusterBehavior) {
    clusterBehaviorRecord.setClusterBehavior(clusterBehavior);
    return this;
  }

  public Record<ClusterBehaviorRecordValue> commit() {
    final var position = writer.writeCommand(ClusterBehaviorIntent.COMMIT, clusterBehaviorRecord);
    return SUCCESS_EXPECTATION.apply(position);
  }
}
