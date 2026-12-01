/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport.v870.processors.common;

import io.camunda.tasklist.schema.SemanticVersion;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;

/**
 * Decides which process record removes a deleted process definition's data from Tasklist. Brokers
 * with draining deletion write DELETED per partition and FULLY_DELETED once all partitions have
 * drained; older 8.7 brokers only write DELETED.
 */
public final class ProcessDefinitionDeletionTrigger {

  static final SemanticVersion FIRST_DRAINING_VERSION = SemanticVersion.fromVersion("8.7.48");

  private ProcessDefinitionDeletionTrigger() {}

  public static boolean isTrigger(final Record<?> record) {
    final String intent = record.getIntent().name();
    if (ProcessIntent.FULLY_DELETED.name().equals(intent)) {
      return true;
    }
    return ProcessIntent.DELETED.name().equals(intent)
        && isFromPreDrainingBroker(record.getBrokerVersion());
  }

  private static boolean isFromPreDrainingBroker(final String brokerVersion) {
    return brokerVersion == null
        || brokerVersion.isBlank()
        || !SemanticVersion.fromVersion(brokerVersion).isAtLeast(FIRST_DRAINING_VERSION.toString());
  }
}
