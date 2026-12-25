/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import static io.camunda.zeebe.engine.processing.policy.PolicyUpdateApplyTest.apply;
import static io.camunda.zeebe.engine.processing.policy.PolicyUpdateApplyTest.uid;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.protocol.record.value.PolicyUpdateRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import org.junit.Rule;
import org.junit.Test;

/**
 * The Hub scheduler rejects a change set that it cannot write as a policy update, and the engine
 * finishes its Hub event as rejected. Each test gets its own engine, as the finished Hub sequence
 * only moves forward.
 */
public final class PolicyUpdateRejectTest {

  @Rule public final EngineRule engine = EngineRule.singlePartition();

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Test
  public void shouldRejectTheChangeSetWithTheReason() {
    // when
    final var reject = rejection(5, "cannot be split");
    engine.writeRecords(rejectCommand(reject));

    // then
    final var rejected = rejected(reject.getUpdateId()).getValue();
    assertThat(rejected.getSeqNo()).isEqualTo(5L);
    assertThat(rejected.getErrorMessage()).isEqualTo("cannot be split");
  }

  @Test
  public void shouldNotApplyAChangeSetOfTheRejectedHubEventLater() {
    // given
    final var reject = rejection(5, "cannot be split");
    engine.writeRecords(rejectCommand(reject));
    rejected(reject.getUpdateId());

    // when
    final var chunk = chunk(5);
    apply(engine, chunk);

    // then
    assertThat(
            RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.APPEND_CHUNK)
                .onlyCommandRejections()
                .filter(record -> record.getValue().getUpdateId().equals(chunk.getUpdateId()))
                .getFirst()
                .getRejectionType())
        .isEqualTo(RejectionType.ALREADY_EXISTS);
  }

  @Test
  public void shouldRejectRejectingAFinishedHubEvent() {
    // given
    final var first = rejection(5, "cannot be split");
    engine.writeRecords(rejectCommand(first));
    rejected(first.getUpdateId());

    // when
    final var again = rejection(5, "another reason");
    engine.writeRecords(rejectCommand(again));

    // then
    assertThat(rejectRejection(again.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.ALREADY_EXISTS);
  }

  @Test
  public void shouldRejectRejectingAnOlderHubEvent() {
    // given
    final var first = rejection(5, "cannot be split");
    engine.writeRecords(rejectCommand(first));
    rejected(first.getUpdateId());

    // when
    final var older = rejection(3, "cannot be split");
    engine.writeRecords(rejectCommand(older));

    // then
    assertThat(rejectRejection(older.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.ALREADY_EXISTS);
  }

  @Test
  public void shouldRejectRejectingAnAppliedHubEvent() {
    // given
    final var applied = chunk(5);
    apply(engine, applied);
    versionCommitted(applied.getUpdateId());

    // when
    final var reject = rejection(5, "cannot be split");
    engine.writeRecords(rejectCommand(reject));

    // then
    assertThat(rejectRejection(reject.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.ALREADY_EXISTS);
  }

  @Test
  public void shouldRejectARejectSentAsClientRequest() {
    // given
    final var reject = rejection(5, "cannot be split");

    // when
    engine.writeRecords(
        RecordToWrite.commandFromRequest("user-" + uid())
            .policyUpdate(PolicyUpdateIntent.REJECT, reject));

    // then the Hub event is not finished, so its change set is still applied
    assertThat(rejectRejection(reject.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.FORBIDDEN);
    final var chunk = chunk(5);
    apply(engine, chunk);
    assertThat(versionCommitted(chunk.getUpdateId())).isNotNull();
  }

  @Test
  public void shouldRejectRejectingWhileAnUpdateIsOpen() {
    // given the first of two chunks of an update
    final var open = chunk(5).setChunkCount(2);
    apply(engine, open);

    // when
    final var reject = rejection(6, "cannot be split");
    engine.writeRecords(rejectCommand(reject));

    // then the open update still receives its last chunk
    assertThat(rejectRejection(reject.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.INVALID_STATE);
    apply(
        engine,
        chunk(5)
            .setUpdateId(open.getUpdateId())
            .setPolicyId(open.getPolicyId())
            .setChunkCount(2)
            .setChunkIndex(1));
    assertThat(
            RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
                .filter(record -> record.getValue().getUpdateId().equals(open.getUpdateId()))
                .exists())
        .isTrue();
  }

  @Test
  public void shouldRejectRejectingWithoutAReason() {
    // when
    final var reject = rejection(5, "");
    engine.writeRecords(rejectCommand(reject));

    // then
    assertThat(rejectRejection(reject.getUpdateId()).getRejectionType())
        .isEqualTo(RejectionType.INVALID_ARGUMENT);
  }

  private static RecordToWrite rejectCommand(final PolicyUpdateRecord reject) {
    return RecordToWrite.commandWithoutClaims().policyUpdate(PolicyUpdateIntent.REJECT, reject);
  }

  private static Record<PolicyUpdateRecordValue> rejected(final String updateId) {
    return RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.REJECTED)
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .getFirst();
  }

  private static Record<PolicyUpdateRecordValue> versionCommitted(final String updateId) {
    return RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.VERSION_COMMITTED)
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .getFirst();
  }

  private static Record<PolicyUpdateRecordValue> rejectRejection(final String updateId) {
    return RecordingExporter.policyUpdateRecords(PolicyUpdateIntent.REJECT)
        .onlyCommandRejections()
        .filter(record -> record.getValue().getUpdateId().equals(updateId))
        .getFirst();
  }

  /** A change set with the sequence that the scheduler rejects. */
  private static PolicyUpdateRecord rejection(final long seqNo, final String reason) {
    return new PolicyUpdateRecord()
        .setPolicyId("policy-" + uid())
        .setSeqNo(seqNo)
        .setUpdateId("update-" + uid())
        .setErrorMessage(reason);
  }

  /** The only chunk of a new update with the sequence. */
  private static PolicyUpdateRecord chunk(final long seqNo) {
    return new PolicyUpdateRecord()
        .setPolicyId("policy-" + uid())
        .setPolicyVersion(seqNo)
        .setBasePolicyVersion(seqNo - 1)
        .setSeqNo(seqNo)
        .setUpdateId("update-" + uid())
        .setChunkIndex(0)
        .setChunkCount(1);
  }
}
