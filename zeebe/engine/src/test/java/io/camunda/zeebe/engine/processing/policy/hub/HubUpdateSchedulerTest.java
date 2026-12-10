/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.changeSet;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noDeletions;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.tenants;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

/**
 * Runs the scheduler against a real engine and the in-memory feed of the fan-out client: it covers
 * how partition 1 reads the feed over the lifecycle of processing, and how it answers each event.
 */
public final class HubUpdateSchedulerTest {

  private final InMemoryHub hub = new InMemoryHub();

  @Rule public final EngineRule engine = InMemoryHub.managedBy(hub, EngineRule.singlePartition());

  @Test
  public void shouldApplyAPolicyChangeSetAndReportItAsApplied() {
    // given
    final var tenantId = "tenant-" + UUID.randomUUID();

    // when
    hub.send(1, delta(tenants(new PolicyTenant(tenantId, "Tenant", null)), noDeletions()));

    // then
    final var report = awaitReport(1);
    assertThat(report.result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(report.lifecycleState()).isEqualTo(LifecycleState.MANAGED);
    assertThat(
            RecordingExporter.tenantRecords(TenantIntent.CREATED).withTenantId(tenantId).exists())
        .isTrue();
  }

  @Test
  public void shouldReportAPolicyChangeSetThatCannotBeAppliedAsRejected() {
    // when
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));

    // then
    final var report = awaitReport(1);
    assertThat(report.result()).isEqualTo(ApplyResult.REJECTED);
    assertThat(report.reason()).contains("SNAPSHOT");
  }

  @Test
  public void shouldAnswerTheEventsInTheOrderOfTheFeed() {
    // when
    hub.send(1, delta(noUpserts(), noDeletions()));
    hub.sendStatus(2);
    hub.send(3, delta(noUpserts(), noDeletions()));

    // then the change sets are reported, and the management status is only acknowledged
    awaitReport(3);
    assertThat(hub.reports()).extracting(ApplyReportV1::seq).containsExactly(1L, 3L);
    assertThat(hub.acknowledged()).containsExactly(2L);
  }

  @Test
  public void shouldContinueAfterTheLastAnsweredEventOnceProcessingResumes() {
    // given a management status answered after the last change set, and a change set that arrived
    // while processing was paused
    hub.send(1, delta(noUpserts(), noDeletions()));
    hub.sendStatus(2);
    awaitAcknowledged(2);
    engine.pauseProcessing(Protocol.DEPLOYMENT_PARTITION);
    hub.send(3, delta(noUpserts(), noDeletions()));

    // when
    engine.resumeProcessing(Protocol.DEPLOYMENT_PARTITION);

    // then the new inbox starts after the management status: it neither answers an event again
    // nor repeats the report of change set 1, which is older than the status
    awaitReport(3);
    assertThat(hub.reports()).extracting(ApplyReportV1::seq).containsExactly(1L, 3L);
    assertThat(hub.acknowledged()).containsExactly(2L);
  }

  @Test
  public void shouldContinueAfterTheLastFinishedChangeSetOnceTheEngineRestarts() {
    // given two change sets the engine finished
    hub.send(1, delta(noUpserts(), noDeletions()));
    hub.send(2, delta(noUpserts(), noDeletions()));
    awaitReport(2);
    engine.stop();
    hub.send(3, delta(noUpserts(), noDeletions()));

    // when
    engine.start();

    // then the new inbox starts with the report of the last finished change set, and answers the
    // next one
    assertThat(awaitReport(3).result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(hub.reports()).extracting(ApplyReportV1::seq).containsExactly(1L, 2L, 2L, 3L);
  }

  /** Moves the clock until the scheduler reported the change set. */
  private ApplyReportV1 awaitReport(final long seqNo) {
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.POLL_INTERVAL);
              assertThat(hub.report(seqNo)).isPresent();
            });
    return hub.report(seqNo).orElseThrow();
  }

  /** Moves the clock until the scheduler acknowledged the management status. */
  private void awaitAcknowledged(final long seqNo) {
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.POLL_INTERVAL);
              assertThat(hub.acknowledged()).contains(seqNo);
            });
  }
}
