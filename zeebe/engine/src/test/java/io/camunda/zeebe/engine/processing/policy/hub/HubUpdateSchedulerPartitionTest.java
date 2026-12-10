/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noDeletions;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

public final class HubUpdateSchedulerPartitionTest {

  private final InMemoryHub hub = new InMemoryHub();

  @Rule
  public final EngineRule engine = InMemoryHub.managedBy(hub, EngineRule.multiplePartition(3));

  @Test
  public void shouldAnswerTheFeedOnlyOnPartitionOne() {
    // given
    hub.send(1, delta(noUpserts(), noDeletions()));

    // when partition 1 answered the change set
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.POLL_INTERVAL);
              assertThat(hub.report(1)).isPresent();
            });
    IntStream.range(0, 5)
        .forEach(cycle -> engine.increaseTime(HubPolicyUpdateSender.POLL_INTERVAL));

    // then no other partition answered it, as each would report it once more
    assertThat(hub.reports()).hasSize(1);
  }
}
