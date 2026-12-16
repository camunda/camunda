/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.systempartition;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.broker.Broker;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** A broker whose system partition is disabled, as it is by default, starts no meta store. */
@ZeebeIntegration
@Timeout(value = 5, unit = TimeUnit.MINUTES)
final class MetaStoreDisabledIT {

  @TestZeebe private final TestStandaloneBroker broker = new TestStandaloneBroker();

  @Test
  void shouldProcessInstancesOnTheDataPartitionsWithoutTheSystemPartition() {
    // given a broker whose flag is off
    try (final var client = broker.newClientBuilder().build()) {
      client
          .newDeployResourceCommand()
          .addProcessModel(
              Bpmn.createExecutableProcess("no-meta-store").startEvent().endEvent().done(),
              "no-meta-store.bpmn")
          .send()
          .join(60, TimeUnit.SECONDS);

      // when
      final var result =
          client
              .newCreateInstanceCommand()
              .bpmnProcessId("no-meta-store")
              .latestVersion()
              .withResult()
              .send()
              .join(60, TimeUnit.SECONDS);

      // then the data partitions work as before and there is no store
      assertThat(result.getProcessInstanceKey()).isPositive();
      assertThat(broker.bean(Broker.class).getBrokerContext().getMetaStore()).isNull();
    }
  }
}
