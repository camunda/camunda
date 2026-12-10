/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

public final class HubPolicyUpdateSchedulerPartitionTest {

  private final InMemoryHub hub = new InMemoryHub();

  @Rule
  public final EngineRule engine = InMemoryHub.managedBy(hub, EngineRule.multiplePartition(3));

  @Test
  public void shouldOpenAnInboxOnlyOnPartitionOne() {
    // given partition 1 has opened its inbox
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.WAIT_INTERVAL);
              assertThat(hub.inboxes).isNotEmpty();
            });

    // when
    IntStream.range(0, 5)
        .forEach(cycle -> engine.increaseTime(HubPolicyUpdateSender.WAIT_INTERVAL));

    // then the other partitions never start one
    assertThat(hub.inboxes).hasSize(1);
  }
}
