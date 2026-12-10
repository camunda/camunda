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

import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.policy.PersistedPolicyUpdate;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

final class HubPolicyUpdateSenderTest {

  /** Small enough that a few tenants fill several chunks. */
  private static final int SMALL_CHUNK_SIZE = 1024;

  private static final Duration WAIT = HubPolicyUpdateSender.WAIT_INTERVAL;

  private final InMemoryHub hub = new InMemoryHub();
  private final FakePolicyUpdateState policyUpdateState = new FakePolicyUpdateState();
  private final PolicyUpdateOutcomes outcomes = new PolicyUpdateOutcomes();
  private final List<PolicyUpdateRecord> written = new ArrayList<>();
  private final List<PolicyUpdateRecord> canceled = new ArrayList<>();
  private final List<PolicyUpdateRecord> rejectCommands = new ArrayList<>();
  private long nowMillis;
  private int chunksPerBatch = Integer.MAX_VALUE;
  private int tooLargeChunkIndex = -1;
  private int attempts;
  private @Nullable FanoutInbox inbox;

  private final HubPolicyUpdateSender sender =
      new HubPolicyUpdateSender(
          policyUpdateState,
          outcomes,
          new PolicyChangeSetSplitter(SMALL_CHUNK_SIZE),
          new InstantSource() {
            @Override
            public Instant instant() {
              return Instant.ofEpochMilli(nowMillis);
            }
          },
          () -> updateId(++attempts),
          new ClientState(0, null));

  @AfterEach
  void closeInbox() {
    if (inbox != null) {
      inbox.close();
    }
  }

  @Test
  void shouldWaitWhileNoChangeSetHasArrived() {
    // when
    final var delay = step();

    // then
    assertThat(delay).isEqualTo(WAIT);
    assertThat(written).isEmpty();
  }

  @Test
  void shouldWriteTheChunksOfAReceivedUpdate() {
    // given
    final var changeSet = delta(policyId(), 1, manyTenants());
    hub.send(1, changeSet);

    // when
    final var receiveDelay = step();
    final var writeDelay = step();

    // then
    assertThat(receiveDelay).isZero();
    assertThat(writeDelay).isEqualTo(WAIT);
    assertThat(written).hasSizeGreaterThan(1).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldWriteTheChunksThatDoNotFitIntoOneBatchInTheNextSteps() {
    // given
    chunksPerBatch = 1;
    final var changeSet = delta(policyId(), 1, manyTenants());
    final var chunks = split(changeSet, 1);
    hub.send(1, changeSet);
    step();

    // when
    final var delays = IntStream.range(0, chunks.size()).mapToObj(batch -> step()).toList();

    // then each batch but the last is followed at once
    assertThat(delays.subList(0, chunks.size() - 1)).containsOnly(Duration.ZERO);
    assertThat(delays.getLast()).isEqualTo(WAIT);
    assertThat(written).containsExactlyElementsOf(chunks);
  }

  @Test
  void shouldAcknowledgeAManagementStatusAndReceiveTheNextChangeSet() {
    // given
    hub.sendStatus(1);
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(2, changeSet);

    // when
    step();
    step();
    step();

    // then
    assertThat(hub.acknowledged()).containsExactly(1L);
    assertThat(written).containsExactlyElementsOf(split(changeSet, 2));
  }

  @Test
  void shouldRejectAChangeSetThatCannotBeSplitOnceTheRejectionIsCommitted() {
    // given
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    step();

    // when the sender writes the rejection
    step();

    // then it is not reported before it is committed
    assertThat(rejectCommands).hasSize(1);
    final var reject = rejectCommands.getFirst();
    assertThat(reject.getSeqNo()).isEqualTo(1L);
    assertThat(reject.getErrorMessage()).isNotEmpty();
    assertThat(written).isEmpty();
    step();
    assertThat(hub.reports()).isEmpty();

    // when the engine committed it
    outcomes.onRejected(reject.getUpdateId(), 1, reject.getErrorMessage());
    step();

    // then
    assertThat(hub.rejected()).containsExactly(Map.entry(1L, reject.getErrorMessage()));
  }

  @Test
  void shouldRejectAChunkThatIsTooLargeForAnEmptyBatch() {
    // given
    chunksPerBatch = 0;
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();

    // when
    step();
    step();

    // then
    assertThat(rejectCommands)
        .singleElement()
        .extracting(PolicyUpdateRecord::getErrorMessage)
        .asString()
        .contains("too large");
  }

  @Test
  void shouldRejectAnUpdateWithATooLargeLaterChunkBeforeWritingAnyChunk() {
    // given an update whose last chunk does not fit into an empty batch
    final var changeSet = delta(policyId(), 1, manyTenants());
    final var chunks = split(changeSet, 1);
    tooLargeChunkIndex = chunks.size() - 1;
    hub.send(1, changeSet);
    step();

    // when
    step();
    step();

    // then no chunk is left open in the engine
    assertThat(rejectCommands)
        .singleElement()
        .extracting(PolicyUpdateRecord::getErrorMessage)
        .asString()
        .contains("Chunk %d".formatted(tooLargeChunkIndex));
    assertThat(written).isEmpty();
  }

  @Test
  void shouldWaitWithARejectionWhileAnotherUpdateIsOpen() {
    // given
    policyUpdateState.open("update-" + UUID.randomUUID());
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    step();

    // when
    final var delays = List.of(step(), step());

    // then
    assertThat(delays).containsOnly(WAIT);
    assertThat(rejectCommands).isEmpty();

    // when the other update ends
    policyUpdateState.close();
    step();

    // then
    assertThat(rejectCommands).hasSize(1);
  }

  @Test
  void shouldWaitWhileAnotherUpdateIsOpen() {
    // given
    policyUpdateState.open("update-" + UUID.randomUUID());
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();

    // when
    final var delays = List.of(step(), step());

    // then
    assertThat(delays).containsOnly(WAIT);
    assertThat(written).isEmpty();

    // when the other update ends
    policyUpdateState.close();
    step();

    // then
    assertThat(written).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldReportTheOutcomeOfAnEarlierAttemptThatIsOpenWithoutWriting() {
    // given an earlier attempt at the change set, for example by a previous leader, that is open
    policyUpdateState.open("update-of-the-previous-leader");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    assertThat(step()).isEqualTo(WAIT);

    // when the earlier attempt is committed
    outcomes.onCommitted("update-of-the-previous-leader", 1);
    policyUpdateState.close();
    step();

    // then
    assertThat(hub.applied()).containsExactly(1L);
    assertThat(written).isEmpty();
  }

  @Test
  void shouldReportAnUpdateAsAppliedOnlyOnceItsVersionIsCommitted() {
    // given an update that is written and open
    final var changeSet = delta(policyId(), 3, noUpserts());
    final var updateId = updateId(1);
    hub.send(1, changeSet);
    step();
    step();
    policyUpdateState.open(updateId);
    step();
    assertThat(hub.reports()).isEmpty();

    // when
    outcomes.onCommitted(updateId, 1);
    final var delay = step();

    // then
    assertThat(delay).isZero();
    assertThat(hub.report(1))
        .hasValueSatisfying(
            report -> {
              assertThat(report.result()).isEqualTo(ApplyResult.APPLIED);
              assertThat(report.reason()).isNull();
              assertThat(report.lifecycleState()).isEqualTo(LifecycleState.MANAGED);
              assertThat(report.targetVersion()).isNotEmpty();
            });
  }

  @Test
  void shouldStartTheNextInboxAfterTheLastReportedChangeSet() {
    // given
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when
    outcomes.onCommitted(updateId(1), 1);
    step();

    // then
    assertThat(sender.answered().lastSequence()).isEqualTo(1L);
    assertThat(sender.answered().lastReport()).isEqualTo(hub.report(1).orElseThrow());
  }

  @Test
  void shouldWriteAnUpdateThatTheEngineFailedAgainAfterABackOffWithoutReporting() {
    // given
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();
    step();

    // when the engine fails the update, which the sender caused, not the change set
    outcomes.onFailed(updateId(1), 1, "the engine's reason");
    final var delay = step();

    // then the change set is neither reported nor acknowledged, and is written again later
    assertThat(delay).isEqualTo(HubPolicyUpdateSender.FAILED_RETRY_DELAY);
    assertThat(hub.reports()).isEmpty();
    assertThat(hub.acknowledged()).isEmpty();
    step();
    step();
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .containsExactly(updateId(1), updateId(2));
  }

  @Test
  void shouldReportAKnownOutcomeWithoutWriting() {
    // given an outcome committed while an earlier copy was sent
    outcomes.onRejected(updateId(1), 1, "rejected before");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();

    // when
    step();

    // then
    assertThat(hub.rejected()).containsExactly(Map.entry(1L, "rejected before"));
    assertThat(written).isEmpty();
  }

  @Test
  void shouldWriteAChangeSetWhoseEarlierAttemptFailedAgainAfterABackOff() {
    // given an earlier attempt that failed while an earlier copy was sent
    outcomes.onFailed(updateId(1), 1, "failed before");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();

    // when
    final var delay = step();

    // then
    assertThat(delay).isEqualTo(HubPolicyUpdateSender.FAILED_RETRY_DELAY);
    assertThat(hub.reports()).isEmpty();
    assertThat(written).isEmpty();
    step();
    step();
    assertThat(written).extracting(PolicyUpdateRecord::getUpdateId).containsExactly(updateId(2));
  }

  @Test
  void shouldStopWritingOnceTheUpdateHasAnOutcome() {
    // given an update whose first batch is written
    chunksPerBatch = 1;
    final var changeSet = delta(policyId(), 1, manyTenants());
    final var updateId = updateId(1);
    hub.send(1, changeSet);
    step();
    step();
    assertThat(written).hasSize(1);

    // when the engine fails it
    outcomes.onFailed(updateId, 1, "the engine's reason");
    step();

    // then
    assertThat(hub.reports()).isEmpty();
    assertThat(written).hasSize(1);
  }

  @Test
  void shouldWriteAnUpdateThatIsNotOpenedInTimeAgainUnderANewUpdateId() {
    // given
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();
    step();

    // when
    nowMillis += HubPolicyUpdateSender.SENT_UPDATE_TIMEOUT.toMillis();
    final var delay = step();

    // then it is delivered and written again
    assertThat(delay).isZero();
    assertThat(hub.reports()).isEmpty();
    step();
    step();
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .describedAs("every attempt is a new update")
        .containsExactly(updateId(1), updateId(2));
  }

  @Test
  void shouldNotDropAnUpdateThatWasSeenOpen() {
    // given an update that was open once, and is no longer open but not committed yet
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();
    step();
    policyUpdateState.open(updateId(1));
    step();
    policyUpdateState.close();

    // when
    nowMillis += HubPolicyUpdateSender.SENT_UPDATE_TIMEOUT.toMillis();
    final var delay = step();

    // then
    assertThat(delay).isEqualTo(WAIT);
    step();
    assertThat(written).hasSize(1);
  }

  @Test
  void shouldWriteTheChangeSetAgainFromANewInboxAfterAReset() {
    // given an update that is written
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();
    step();

    // when the scheduler opens a new inbox, which resets the sender
    reopenInbox();
    step();
    step();

    // then
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .containsExactly(updateId(1), updateId(2));
  }

  @Test
  void shouldCancelAnUpdateLeftBufferingBeforeReceivingAChangeSet() {
    // given an update that a previous leader left buffering
    final var cancel = new PolicyUpdateRecord().setUpdateId("update-of-the-previous-leader");
    policyUpdateState.open("update-of-the-previous-leader");
    sender.takeOver(cancel);

    // when
    final var delays = List.of(step(), step());

    // then it is canceled once
    assertThat(canceled).containsExactly(cancel);
    assertThat(delays).containsOnly(WAIT);
  }

  @Test
  void shouldWriteTheChangeSetOfACanceledUpdateAgainUnderANewUpdateId() {
    // given an update that a previous leader left buffering, and its change set
    policyUpdateState.open("update-of-the-previous-leader");
    sender.takeOver(new PolicyUpdateRecord().setUpdateId("update-of-the-previous-leader"));
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();
    step();
    assertThat(step()).isEqualTo(WAIT);

    // when the cancel is committed
    policyUpdateState.close();
    step();

    // then
    assertThat(written).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldReportTheOutcomeOfAnUpdateLeftApplyingOnceItFinishes() {
    // given an update that a previous leader left applying, which is committed before its change
    // set is delivered again
    outcomes.onCommitted("update-of-the-previous-leader", 1);
    hub.send(1, delta(policyId(), 1, noUpserts()));

    // when
    step();
    step();

    // then it is reported without writing it again
    assertThat(hub.applied()).containsExactly(1L);
    assertThat(written).isEmpty();
    assertThat(canceled).isEmpty();
  }

  @Test
  void shouldWaitWhileAnUpdateLeftApplyingIsOpen() {
    // given an update that a previous leader left applying, and its change set
    policyUpdateState.open("update-of-the-previous-leader");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();

    // when
    final var delays = List.of(step(), step());

    // then
    assertThat(delays).containsOnly(WAIT);
    assertThat(written).isEmpty();
    assertThat(canceled).isEmpty();
  }

  @Test
  void shouldStillTakeOverAfterAReset() {
    // given
    final var cancel = new PolicyUpdateRecord().setUpdateId("update-of-the-previous-leader");
    sender.takeOver(cancel);

    // when the scheduler opens its inbox, which resets the sender
    sender.reset();
    step();

    // then
    assertThat(canceled).containsExactly(cancel);
  }

  private Duration step() {
    if (inbox == null) {
      inbox = hub.inbox("physical-tenant");
      inbox.start(sender.answered());
    }
    return sender.step(new FakeResultBuilder(), inbox);
  }

  /** As the scheduler does once processing resumes. */
  private void reopenInbox() {
    if (inbox != null) {
      inbox.close();
      inbox = null;
    }
    sender.reset();
  }

  private static List<PolicyUpdateRecord> split(
      final PolicyChangeSetV1 changeSet, final long seqNo) {
    return new PolicyChangeSetSplitter(SMALL_CHUNK_SIZE).split(changeSet, seqNo, updateId(1)).get();
  }

  /** The ID the sender gives its update at the given attempt, counting from 1. */
  private static String updateId(final int attempt) {
    return "update-" + attempt;
  }

  /** Enough tenants to fill several small chunks. */
  private static PolicyUpserts manyTenants() {
    return tenants(
        IntStream.range(0, 30)
            .mapToObj(index -> new PolicyTenant("tenant-" + index, "Tenant " + index, null))
            .toArray(PolicyTenant[]::new));
  }

  private static String policyId() {
    return "policy-" + UUID.randomUUID();
  }

  private static final class FakePolicyUpdateState implements PolicyUpdateState {

    private @Nullable PersistedPolicyUpdate openUpdate;

    void open(final String updateId) {
      openUpdate =
          new PersistedPolicyUpdate().setUpdate(new PolicyUpdateRecord().setUpdateId(updateId));
    }

    void close() {
      openUpdate = null;
    }

    @Override
    public Optional<PersistedPolicyUpdate> getOpenUpdate() {
      return Optional.ofNullable(openUpdate);
    }

    @Override
    public Optional<PolicyUpdateRecord> getChunk(final String updateId, final int chunkIndex) {
      return Optional.empty();
    }
  }

  /**
   * One batch, which holds {@link #chunksPerBatch} chunks, and never the chunk with index {@link
   * #tooLargeChunkIndex}; it adds them to {@link #written}. A cancel or a rejection always fits.
   */
  private final class FakeResultBuilder implements TaskResultBuilder {

    private int appended;

    @Override
    public boolean appendCommandRecord(
        final long key,
        final Intent intent,
        final UnifiedRecordValue value,
        final FollowUpCommandMetadata metadata) {
      if (intent == PolicyUpdateIntent.CANCEL) {
        canceled.add((PolicyUpdateRecord) value);
        return true;
      }
      if (intent == PolicyUpdateIntent.REJECT) {
        rejectCommands.add((PolicyUpdateRecord) value);
        return true;
      }
      assertThat(intent).isEqualTo(PolicyUpdateIntent.APPEND_CHUNK);
      if (appended >= chunksPerBatch || isTooLarge(value)) {
        return false;
      }
      appended++;
      written.add((PolicyUpdateRecord) value);
      return true;
    }

    @Override
    public boolean canAppendRecords(
        final List<? extends UnifiedRecordValue> value, final FollowUpCommandMetadata metadata) {
      return value.size() + appended <= chunksPerBatch
          && value.stream().noneMatch(this::isTooLarge);
    }

    private boolean isTooLarge(final UnifiedRecordValue value) {
      return value instanceof final PolicyUpdateRecord chunk
          && chunk.getChunkIndex() == tooLargeChunkIndex;
    }

    @Override
    public TaskResult build() {
      throw new UnsupportedOperationException("The sender never builds the result");
    }
  }
}
