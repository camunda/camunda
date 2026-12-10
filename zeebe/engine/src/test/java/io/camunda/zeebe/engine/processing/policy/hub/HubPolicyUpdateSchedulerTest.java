/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import static io.camunda.zeebe.engine.processing.policy.PolicyUpdateApplyTest.apply;
import static io.camunda.zeebe.engine.processing.policy.PolicyUpdateApplyTest.uid;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.changeSet;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noDeletions;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.tenants;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyMembership;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyDeleteEntry;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateEntityType;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateRecordValue;
import io.camunda.zeebe.protocol.record.value.RoleRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

/**
 * Runs the scheduler against a real engine: it covers the lifecycle, and the wiring of the
 * post-commit outcomes. {@link HubPolicyUpdateSenderTest} covers the phases of the sender.
 */
public final class HubPolicyUpdateSchedulerTest {

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final InMemoryHub hub = new InMemoryHub();

  @Rule public final EngineRule engine = InMemoryHub.managedBy(hub, EngineRule.singlePartition());

  @Test
  public void shouldStartReadingTheFeedAfterTheCommittedSequence() {
    // when
    final var inbox = awaitInbox(0);

    // then
    assertThat(inbox.started()).isEqualTo(new ClientState(0, null));
  }

  @Test
  public void shouldReportAnUpdateAsAppliedOnceItsVersionIsCommitted() {
    // given
    awaitInbox(0);
    final var tenantId = "tenant-" + uid();
    final var changeSet =
        delta("policy-" + uid(), 1, tenants(new PolicyTenant(tenantId, "Tenant", null)));

    // when
    hub.send(1, changeSet);

    // then the update is applied and committed, and reported after that
    final var committed = committed(changeSet, 1L);
    assertThat(
            RecordingExporter.tenantRecords(TenantIntent.CREATED)
                .withTenantId(tenantId)
                .getFirst()
                .getPosition())
        .isLessThan(committed.getPosition());
    assertThat(awaitReport(1).result()).isEqualTo(ApplyResult.APPLIED);
  }

  @Test
  public void shouldWriteTheNextChangeSetOnceAnUpdateIsApplied() {
    // given
    awaitInbox(0);
    final var changeSet = delta("policy-" + uid(), 1, noUpserts());

    // when
    hub.send(1, changeSet);
    assertThat(awaitReport(1).result()).isEqualTo(ApplyResult.APPLIED);

    // then the next change set is applied, and the chunk of the first was written only once
    final var next = delta(changeSet.policyId(), 2, noUpserts());
    hub.send(2, next);
    assertThat(awaitReport(2).result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(
            RecordingExporter.policyUpdateRecords()
                .limit(
                    record ->
                        record.getIntent() == PolicyUpdateIntent.VERSION_COMMITTED
                            && record.getValue().getSeqNo() == 2L)
                .filter(
                    record ->
                        record.getIntent() == PolicyUpdateIntent.APPEND_CHUNK
                            && record.getValue().getSeqNo() == 1L))
        .hasSize(1);
  }

  @Test
  public void shouldApplyAChangeSetAgainWhoseUpdateTheEngineFails() {
    // given an earlier attempt at the change set, of two chunks, which is still open
    awaitInbox(0);
    final var updateId = "update-" + uid();
    apply(engine, chunk(updateId, 1, 0, 2));
    final var changeSet = delta("policy-" + uid(), 1, noUpserts());
    hub.send(1, changeSet);
    passCycles(3);

    // when its second chunk has another policy version, which fails the update
    apply(engine, chunk(updateId, 1, 1, 2).setPolicyVersion(3));

    // then the failure is not reported, and the change set is applied under a new update ID
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.FAILED)
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .await();
    assertThat(awaitReport(1).result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(committed(changeSet, 1L).getValue().getUpdateId()).isNotEqualTo(updateId);
  }

  @Test
  public void shouldRejectAChangeSetThatCannotBeSplitOnceTheRejectionIsCommitted() {
    // given
    awaitInbox(0);

    // when
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));

    // then the engine finishes it as rejected, and the scheduler reports that
    final var rejected =
        RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.REJECTED)
            .filter(record -> record.getValue().getSeqNo() == 1L)
            .getFirst();
    final var report = awaitReport(1);
    assertThat(report.result()).isEqualTo(ApplyResult.REJECTED);
    assertThat(report.reason()).isEqualTo(rejected.getValue().getErrorMessage());
  }

  @Test
  public void shouldRejectAChangeSetWhoseIdentityCommandIsRejectedAndApplyTheNext() {
    // given
    awaitInbox(0);
    final var missingGroupId = "group-" + uid();
    final var changeSet =
        delta(
            "policy-" + uid(),
            1,
            new PolicyUpserts(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                List.of(new PolicyMembership("GROUP", missingGroupId, "USER", "user-" + uid())),
                List.of()));

    // when
    hub.send(1, changeSet);

    // then the change set is reported as rejected, as it would be rejected again
    final var report = awaitReport(1);
    assertThat(report.result()).isEqualTo(ApplyResult.REJECTED);
    assertThat(report.reason()).contains("GROUP.ADD_ENTITY", "NOT_FOUND", missingGroupId);

    // and the next change set of the policy is applied
    hub.send(2, delta(changeSet.policyId(), 2, noUpserts()));
    assertThat(awaitReport(2).result()).isEqualTo(ApplyResult.APPLIED);
  }

  @Test
  public void shouldStartAfterTheRejectedChangeSetWithItsReportAfterARestart() {
    // given a change set that is reported as rejected
    awaitInbox(0);
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    final var report = awaitReport(1);

    // when the engine restarts, and replays the log
    engine.stop();
    engine.start();

    // then the new inbox starts after it, with the same report
    assertThat(awaitInbox(1).started()).isEqualTo(new ClientState(1, report));
  }

  @Test
  public void shouldStartBeforeAnUpdateTheEngineFailedAfterARestart() {
    // given an update that the engine failed, before the scheduler writes its change set again
    awaitInbox(0);
    final var updateId = "update-" + uid();
    apply(engine, chunk(updateId, 1, 0, 2));
    hub.send(1, delta("policy-" + uid(), 1, noUpserts()));
    passCycles(3);
    apply(engine, chunk(updateId, 1, 1, 2).setPolicyVersion(3));
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.FAILED)
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .await();

    // when the engine restarts, and replays the log
    engine.stop();
    engine.start();

    // then the new inbox receives the change set again, as its Hub sequence is not finished
    assertThat(awaitInbox(1).started()).isEqualTo(new ClientState(0, null));
    assertThat(hub.reports()).isEmpty();
  }

  @Test
  public void shouldCancelAnUpdateLeftBufferingAfterARestartAndApplyItsChangeSetAgain() {
    // given an update that is left with one of its two chunks buffered
    awaitInbox(0);
    final var leftOpen = chunk("update-" + uid(), 1, 0, 2);
    apply(engine, leftOpen);
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.CHUNK_APPENDED)
        .filter(record -> record.getValue().getUpdateId().equals(leftOpen.getUpdateId()))
        .await();

    // when the engine restarts, as after a leader change
    engine.stop();
    engine.start();

    // then the update is canceled, and its change set is applied under a new update ID
    assertThat(
            RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.CANCELED)
                .filter(record -> record.getValue().getUpdateId().equals(leftOpen.getUpdateId()))
                .exists())
        .isTrue();
    awaitInbox(1);
    final var changeSet = delta("policy-" + uid(), 1, noUpserts());
    hub.send(1, changeSet);
    assertThat(awaitReport(1).result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(committed(changeSet, 1L).getValue().getUpdateId())
        .isNotEqualTo(leftOpen.getUpdateId());
  }

  @Test
  public void shouldWaitForAnUpdateLeftApplyingAfterARestart() {
    // given an update that is held while applying: its first chunk is applied, and its last one
    // cannot be applied, so it stays open
    awaitInbox(0);
    final var updateId = "update-" + uid();
    final var roleId = "role-" + uid();
    apply(engine, chunk(updateId, 1, 0, 2).setRoles(List.<RoleRecordValue>of(role(roleId))));
    apply(
        engine,
        chunk(updateId, 1, 1, 2)
            .setDeletes(
                List.of(
                    new PolicyDeleteEntry()
                        .setEntityType(PolicyUpdateEntityType.UNSPECIFIED)
                        .setId("entity-" + uid()))));
    RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.APPLY_CHUNK)
        .onlyCommandRejections()
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .await();

    // when the engine restarts, and its change set is delivered again
    engine.stop();
    engine.start();
    awaitInbox(1);
    hub.send(1, delta("policy-" + uid(), 1, noUpserts()));
    passCycles(5);

    // then the update is neither canceled nor written again, and the change set is not reported
    final var marker = chunk("marker-" + uid(), 2, 0, 2);
    apply(engine, marker);
    assertThat(
            RecordingExporter.policyUpdateRecords()
                .limit(
                    record ->
                        record.getIntent() == PolicyUpdateIntent.APPEND_CHUNK
                            && record.getValue().getUpdateId().equals(marker.getUpdateId()))
                .filter(
                    record ->
                        record.getIntent() == PolicyUpdateIntent.CANCEL
                            || (record.getIntent() == PolicyUpdateIntent.APPEND_CHUNK
                                && record.getValue().getSeqNo() == 1L
                                && !record.getValue().getUpdateId().equals(updateId))))
        .isEmpty();
    assertThat(hub.report(1)).isEmpty();
  }

  @Test
  public void shouldReceiveAChangeSetAgainOnceProcessingResumes() {
    // given a change set that waits for another open update
    final var inbox = awaitInbox(0);
    final var openUpdateId = "update-" + uid();
    apply(engine, chunk(openUpdateId, 1, 0, 2));
    hub.send(2, delta("policy-" + uid(), 2, noUpserts()));
    passCycles(3);

    // when processing pauses
    engine.pauseProcessing(Protocol.DEPLOYMENT_PARTITION);

    // then the inbox is closed without a report
    Awaitility.await().untilAsserted(() -> assertThat(inbox.isClosed()).isTrue());
    assertThat(hub.reports()).isEmpty();

    // when processing resumes and the open update ends
    engine.resumeProcessing(Protocol.DEPLOYMENT_PARTITION);
    final var next = awaitInbox(1);
    apply(engine, chunk(openUpdateId, 1, 1, 2));

    // then the new inbox delivers the change set again from the committed sequence, which was
    // still 0 when it started
    assertThat(awaitReport(2).result()).isEqualTo(ApplyResult.APPLIED);
    assertThat(next.started()).isEqualTo(new ClientState(0, null));
  }

  private InMemoryHub.RecordingInbox awaitInbox(final int index) {
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.WAIT_INTERVAL);
              assertThat(hub.inboxes).hasSizeGreaterThan(index);
              assertThat(hub.inboxes.get(index).started()).isNotNull();
            });
    return hub.inboxes.get(index);
  }

  /** Moves the clock until the scheduler reported the change set. */
  private ApplyReportV1 awaitReport(final long seqNo) {
    Awaitility.await()
        .untilAsserted(
            () -> {
              engine.increaseTime(HubPolicyUpdateSender.WAIT_INTERVAL);
              assertThat(hub.report(seqNo)).isPresent();
            });
    return hub.report(seqNo).orElseThrow();
  }

  private Record<PolicyUpdateRecordValue> committed(
      final PolicyChangeSetV1 changeSet, final long seqNo) {
    return RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
        .filter(record -> record.getValue().getSeqNo() == seqNo)
        .filter(record -> record.getValue().getPolicyId().equals(changeSet.policyId()))
        .getFirst();
  }

  private void passCycles(final int cycles) {
    IntStream.range(0, cycles)
        .forEach(cycle -> engine.increaseTime(HubPolicyUpdateSender.WAIT_INTERVAL));
  }

  private static RoleRecord role(final String roleId) {
    return new RoleRecord().setRoleId(roleId).setName(roleId);
  }

  private static PolicyUpdateRecord chunk(
      final String updateId, final long seqNo, final int chunkIndex, final int chunkCount) {
    return new PolicyUpdateRecord()
        .setPolicyId("policy-" + updateId)
        .setPolicyVersion(seqNo)
        .setBasePolicyVersion(seqNo - 1)
        .setSeqNo(seqNo)
        .setUpdateId(updateId)
        .setChunkIndex(chunkIndex)
        .setChunkCount(chunkCount);
  }
}
