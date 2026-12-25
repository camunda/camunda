/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noDeletions;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.zeebe.engine.util.EngineRule;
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
    awaitReport(1);

    // when a second change set is answered, which gives any other partition several more cycles to
    // answer the first one too
    hub.send(2, delta(noUpserts(), noDeletions()));
    awaitReport(2);

    // then no other partition answered them, as each would report them once more
    assertThat(hub.reports()).extracting(ApplyReportV1::seq).containsExactly(1L, 2L);
  }

  private void awaitReport(final long seqNo) {
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubFeedReader.IDLE_INTERVAL);
              assertThat(hub.report(seqNo)).isPresent();
            });
  }
}
