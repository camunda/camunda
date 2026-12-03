/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.tasklist.zeebeimport.v870.processors.common;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.tasklist.zeebeimport.v870.record.Intent;
import io.camunda.tasklist.zeebeimport.v870.record.RecordImpl;
import io.camunda.tasklist.zeebeimport.v870.record.value.deployment.DeployedProcessImpl;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ProcessDefinitionDeletionTriggerTest {

  @ParameterizedTest
  @ValueSource(strings = {"8.7.0", "8.7.47", "8.7.47-SNAPSHOT"})
  void shouldDeleteOnDeletedFromPreDrainingBroker(final String brokerVersion) {
    // given
    final var record = processRecord(Intent.DELETED, brokerVersion);

    // when
    final boolean trigger = ProcessDefinitionDeletionTrigger.isTrigger(record);

    // then
    assertThat(trigger).isTrue();
  }

  @ParameterizedTest
  @ValueSource(strings = {"8.7.48", "8.7.48-SNAPSHOT", "8.7.49"})
  void shouldNotDeleteOnDeletedFromDrainingBroker(final String brokerVersion) {
    // given
    final var record = processRecord(Intent.DELETED, brokerVersion);

    // when
    final boolean trigger = ProcessDefinitionDeletionTrigger.isTrigger(record);

    // then
    assertThat(trigger).isFalse();
  }

  @Test
  void shouldDeleteOnFullyDeleted() {
    // given
    final var record = processRecord(Intent.FULLY_DELETED, "8.7.48");

    // when
    final boolean trigger = ProcessDefinitionDeletionTrigger.isTrigger(record);

    // then
    assertThat(trigger).isTrue();
  }

  @Test
  void shouldNotDeleteOnOtherIntents() {
    // given
    final var record = processRecord(Intent.CREATED, "8.7.0");

    // when
    final boolean trigger = ProcessDefinitionDeletionTrigger.isTrigger(record);

    // then
    assertThat(trigger).isFalse();
  }

  private static RecordImpl<DeployedProcessImpl> processRecord(
      final Intent intent, final String brokerVersion) {
    final var record = new RecordImpl<DeployedProcessImpl>();
    record.setIntent(intent);
    record.setBrokerVersion(brokerVersion);
    return record;
  }
}
