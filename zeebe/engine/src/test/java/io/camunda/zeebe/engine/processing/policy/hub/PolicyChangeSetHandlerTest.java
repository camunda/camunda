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
import io.camunda.fanout.client.FeedDelivery;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.fanout.protocol.model.PolicyChangeSetKind;
import io.camunda.fanout.protocol.model.PolicyChangeSetV1;
import io.camunda.fanout.protocol.model.PolicyTenant;
import io.camunda.fanout.protocol.model.PolicyUpserts;
import io.camunda.zeebe.engine.processing.hub.HubEventHandler;
import io.camunda.zeebe.engine.processing.hub.InMemoryHub;
import io.camunda.zeebe.engine.state.immutable.HubEventState;
import io.camunda.zeebe.engine.state.immutable.PolicyUpdateState;
import io.camunda.zeebe.engine.state.policy.PersistedPolicyUpdate;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.UUID;
import java.util.stream.IntStream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Runs the handler step by step against fakes of the engine state and of one batch, for what a
 * running engine cannot be made to do on demand: batches that are full or take nothing, an update
 * that fails or is never opened. Each {@link #step} takes a change set from the in-memory feed, or
 * runs one step of its task and answers it with the report, as the Hub feed reader does.
 */
final class PolicyChangeSetHandlerTest {

  /** Small enough that a few tenants fill several chunks. */
  private static final int SMALL_CHUNK_SIZE = 1024;

  private final InMemoryHub hub = new InMemoryHub();
  private final FakeHubEventState hubEventState = new FakeHubEventState();
  private final FakePolicyUpdateState policyUpdateState = new FakePolicyUpdateState();
  private final List<PolicyUpdateRecord> written = new ArrayList<>();
  private final List<PolicyUpdateRecord> rejectCommands = new ArrayList<>();
  private int chunksPerBatch = Integer.MAX_VALUE;
  private boolean noCommandFits;
  private int attempts;
  private @Nullable FanoutInbox inbox;
  private @Nullable FeedDelivery delivery;
  private HubEventHandler.@Nullable Task task;

  private final PolicyChangeSetHandler handler =
      new PolicyChangeSetHandler(
          hubEventState,
          policyUpdateState,
          new PolicyChangeSetSplitter(SMALL_CHUNK_SIZE),
          () -> updateId(++attempts));

  @AfterEach
  void closeInbox() {
    if (inbox != null) {
      inbox.close();
    }
  }

  @Test
  void shouldWriteTheChunksOfAReceivedUpdate() {
    // given
    final var changeSet = delta(policyId(), 1, manyTenants());
    hub.send(1, changeSet);

    // when
    step();
    step();

    // then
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
    IntStream.range(0, chunks.size()).forEach(batch -> step());

    // then each batch writes the chunks that fit
    assertThat(written).containsExactlyElementsOf(chunks);
  }

  @Test
  void shouldReportAnUpdateAsAppliedOnlyOnceTheEngineAppliedIt() {
    // given an update that is written and being applied
    hub.send(1, delta(policyId(), 3, noUpserts()));
    step();
    step();
    hubEventState.set(1, HubEventState.HubEventStatus.APPLYING, null);
    step();
    assertThat(hub.reports()).isEmpty();

    // when
    hubEventState.set(1, HubEventState.HubEventStatus.APPLIED, null);
    step();

    // then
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
  void shouldRejectAChangeSetThatCannotBeSplitOnceTheEngineRejectedIt() {
    // given
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    step();

    // when the task writes the rejection
    step();

    // then it is not reported before the engine rejected it
    assertThat(rejectCommands).hasSize(1);
    final var reject = rejectCommands.getFirst();
    assertThat(reject.getSeqNo()).isEqualTo(1L);
    assertThat(reject.getErrorMessage()).isNotEmpty();
    assertThat(written).isEmpty();
    step();
    assertThat(hub.reports()).isEmpty();

    // when the engine rejected it
    hubEventState.set(1, HubEventState.HubEventStatus.REJECTED, reject.getErrorMessage());
    step();

    // then
    assertThat(hub.reports())
        .singleElement()
        .satisfies(
            report -> {
              assertThat(report.result()).isEqualTo(ApplyResult.REJECTED);
              assertThat(report.reason()).isEqualTo(reject.getErrorMessage());
            });
  }

  @Test
  void shouldKeepTryingAChunkThatFitsNoEmptyBatch() {
    // given a chunk that no batch takes, as when the maximum message size is below the budget
    noCommandFits = true;
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();

    // when
    step();
    step();
    step();

    // then the task neither spins nor rejects the change set, which is valid
    assertThat(written).isEmpty();
    assertThat(rejectCommands).isEmpty();

    // when the batch takes it
    noCommandFits = false;
    step();

    // then
    assertThat(written).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldKeepTryingARejectionThatFitsNoEmptyBatch() {
    // given
    noCommandFits = true;
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    step();

    // when
    step();
    step();
    step();

    // then
    assertThat(rejectCommands).isEmpty();

    // when the batch takes it
    noCommandFits = false;
    step();

    // then
    assertThat(rejectCommands)
        .singleElement()
        .extracting(PolicyUpdateRecord::getSeqNo)
        .isEqualTo(1L);
  }

  @Test
  void shouldWaitWithARejectionWhileAnotherUpdateIsOpen() {
    // given
    policyUpdateState.open("update-" + UUID.randomUUID());
    hub.send(1, changeSet(PolicyChangeSetKind.SNAPSHOT, noUpserts(), noDeletions()));
    step();

    // when
    step();
    step();

    // then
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
    step();
    step();

    // then
    assertThat(written).isEmpty();

    // when the other update ends
    policyUpdateState.close();
    step();

    // then
    assertThat(written).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldReportAnEarlierAttemptThatIsOpenOnceItIsAppliedWithoutWriting() {
    // given an earlier attempt at the change set, for example by a previous leader, being applied
    policyUpdateState.open("update-of-the-previous-leader");
    hubEventState.set(1, HubEventState.HubEventStatus.APPLYING, null);
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when the earlier attempt is applied
    hubEventState.set(1, HubEventState.HubEventStatus.APPLIED, null);
    policyUpdateState.close();
    step();

    // then
    assertThat(hub.reports())
        .extracting(ApplyReportV1::result)
        .containsExactly(ApplyResult.APPLIED);
    assertThat(written).isEmpty();
  }

  @Test
  void shouldReportAFinishedChangeSetWithoutWriting() {
    // given the engine rejected the change set while an earlier copy was delivered
    hubEventState.set(1, HubEventState.HubEventStatus.REJECTED, "rejected before");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();

    // when
    step();

    // then
    assertThat(hub.reports())
        .singleElement()
        .extracting(ApplyReportV1::reason)
        .isEqualTo("rejected before");
    assertThat(written).isEmpty();
  }

  @ParameterizedTest
  @EnumSource(
      value = HubEventState.HubEventStatus.class,
      names = {"ERROR", "CANCELED"})
  void shouldWriteTheChangeSetAgainUnderANewUpdateIdOnceTheEngineDiscardedItsUpdate(
      final HubEventState.HubEventStatus status) {
    // given an update that is written
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when the engine discards it, even between two polls
    policyUpdateState.discard(updateId(1));
    hubEventState.set(1, status, "the engine's reason");
    step();

    // then the change set is neither reported nor acknowledged, and is written again
    assertThat(hub.reports()).isEmpty();
    assertThat(hub.acknowledged()).isEmpty();
    step();
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .describedAs("every attempt is a new update")
        .containsExactly(updateId(1), updateId(2));
  }

  @Test
  void shouldWriteAChangeSetWhoseEarlierAttemptFailed() {
    // given an earlier attempt that failed
    policyUpdateState.discard("update-of-an-earlier-attempt");
    hubEventState.set(1, HubEventState.HubEventStatus.ERROR, "failed before");
    final var changeSet = delta(policyId(), 1, noUpserts());
    hub.send(1, changeSet);
    step();

    // when
    step();

    // then
    assertThat(hub.reports()).isEmpty();
    assertThat(written).containsExactlyElementsOf(split(changeSet, 1));
  }

  @Test
  void shouldNotTakeTheFailureOfAnEarlierAttemptAsItsOwn() {
    // given a new attempt that is written after an earlier attempt failed
    policyUpdateState.discard("update-of-an-earlier-attempt");
    hubEventState.set(1, HubEventState.HubEventStatus.ERROR, "failed before");
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when the engine did not process the new attempt yet
    step();

    // then the task keeps waiting for it
    step();
    assertThat(written).extracting(PolicyUpdateRecord::getUpdateId).containsExactly(updateId(1));
  }

  @Test
  void shouldNotWriteAChunkAgainWhileTheChangeSetIsNotFinished() {
    // given an update that is written
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when the engine takes long to finish it
    IntStream.range(0, 5).forEach(ignored -> step());

    // then
    assertThat(written).extracting(PolicyUpdateRecord::getUpdateId).containsExactly(updateId(1));
  }

  @Test
  void shouldWriteTheChangeSetAgainFromANewInboxAfterAReset() {
    // given an update that is written
    hub.send(1, delta(policyId(), 1, noUpserts()));
    step();
    step();

    // when the scheduler opens a new inbox, which drops the task
    reopenInbox();
    step();
    step();

    // then
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .containsExactly(updateId(1), updateId(2));
  }

  @Test
  void shouldWaitForTheOpenUpdateOfADroppedTaskAfterAReset() {
    // given an update that is written, and that the engine opened but did not complete
    hub.send(1, delta(policyId(), 1, manyTenants()));
    step();
    step();
    policyUpdateState.open(updateId(1));

    // when the scheduler opens a new inbox, which drops the task
    reopenInbox();
    step();
    step();
    step();
    step();

    // then the new task waits for the open update, which nothing ends yet: this is the known gap
    // of the handler, and taking over or canceling the dropped update changes this test
    assertThat(written).extracting(PolicyUpdateRecord::getUpdateId).containsOnly(updateId(1));
    assertThat(rejectCommands).isEmpty();
    assertThat(hub.reports()).isEmpty();
  }

  /** Takes the next change set, or runs one step of its task, as the Hub feed reader does. */
  private void step() {
    if (inbox == null) {
      inbox = hub.inbox();
      inbox.start(new ClientState(0, null));
    }
    final var current = task;
    if (current == null) {
      final var next = inbox.peek();
      if (next.isEmpty()) {
        return;
      }
      delivery = next.get();
      task = handler.start((PolicyChangeSetEvent) next.get().event());
      return;
    }
    current
        .step(new FakeResultBuilder())
        .ifPresent(
            report -> {
              Objects.requireNonNull(delivery).respond(report);
              task = null;
            });
  }

  /** As the scheduler does once processing resumes: the new inbox delivers the change set again. */
  private void reopenInbox() {
    if (inbox != null) {
      inbox.close();
      inbox = null;
    }
    task = null;
  }

  private static List<PolicyUpdateRecord> split(
      final PolicyChangeSetV1 changeSet, final long seqNo) {
    return new PolicyChangeSetSplitter(SMALL_CHUNK_SIZE).split(changeSet, seqNo, updateId(1)).get();
  }

  /** The ID the handler gives the update at the given attempt, counting from 1. */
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

  /** The Hub events by sequence, as the appliers leave them. */
  private static final class FakeHubEventState implements HubEventState {

    private final TreeMap<Long, HubEvent> events = new TreeMap<>();

    void set(final long seqNo, final HubEventStatus status, final @Nullable String reason) {
      events.put(seqNo, new HubEvent(seqNo, HubEventType.POLICY_UPDATE, status, reason));
    }

    @Override
    public Optional<HubEvent> getLast() {
      return Optional.ofNullable(events.lastEntry()).map(entry -> entry.getValue());
    }

    @Override
    public Optional<HubEvent> getLastFinished() {
      return events.descendingMap().values().stream()
          .filter(event -> event.status().isFinished())
          .findFirst();
    }

    @Override
    public OptionalLong getLastAppliedSeqNo() {
      return events.descendingMap().values().stream()
          .filter(event -> event.status() == HubEventStatus.APPLIED)
          .mapToLong(HubEvent::seqNo)
          .findFirst();
    }
  }

  private static final class FakePolicyUpdateState implements PolicyUpdateState {

    private @Nullable PersistedPolicyUpdate openUpdate;
    private @Nullable String lastDiscardedUpdateId;

    void open(final String updateId) {
      openUpdate =
          new PersistedPolicyUpdate().setUpdate(new PolicyUpdateRecord().setUpdateId(updateId));
    }

    void close() {
      openUpdate = null;
    }

    /** As the failed and canceled appliers do. */
    void discard(final String updateId) {
      openUpdate = null;
      lastDiscardedUpdateId = updateId;
    }

    @Override
    public Optional<PersistedPolicyUpdate> getOpenUpdate() {
      return Optional.ofNullable(openUpdate);
    }

    @Override
    public Optional<PolicyUpdateRecord> getChunk(final String updateId, final int chunkIndex) {
      return Optional.empty();
    }

    @Override
    public Optional<String> getLastDiscardedUpdateId() {
      return Optional.ofNullable(lastDiscardedUpdateId);
    }
  }

  /**
   * One batch, which holds {@link #chunksPerBatch} chunks; it adds them to {@link #written}. A
   * rejection always fits. While {@link #noCommandFits} is set, it takes no command.
   */
  private final class FakeResultBuilder implements TaskResultBuilder {

    private int appended;

    @Override
    public boolean appendCommandRecord(
        final long key,
        final Intent intent,
        final MsgpackRecordValue value,
        final FollowUpCommandMetadata metadata) {
      if (noCommandFits) {
        return false;
      }
      if (intent == PolicyUpdateIntent.REJECT) {
        rejectCommands.add((PolicyUpdateRecord) value);
        return true;
      }
      assertThat(intent).isEqualTo(PolicyUpdateIntent.APPEND_CHUNK);
      if (appended >= chunksPerBatch) {
        return false;
      }
      appended++;
      written.add((PolicyUpdateRecord) value);
      return true;
    }

    @Override
    public boolean canAppendRecords(
        final List<? extends MsgpackRecordValue> value, final FollowUpCommandMetadata metadata) {
      throw new UnsupportedOperationException("The task writes without asking first");
    }

    @Override
    public TaskResult build() {
      throw new UnsupportedOperationException("The task never builds the result");
    }
  }
}
