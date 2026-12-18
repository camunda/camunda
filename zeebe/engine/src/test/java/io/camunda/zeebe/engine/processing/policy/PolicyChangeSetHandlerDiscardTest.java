/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy;

import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.delta;
import static io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSets.noUpserts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.zeebe.engine.processing.hub.HubEventHandler;
import io.camunda.zeebe.engine.processing.hub.InMemoryHub;
import io.camunda.zeebe.engine.processing.policy.hub.PolicyChangeSetHandler;
import io.camunda.zeebe.engine.state.appliers.PolicyUpdateCanceledApplier;
import io.camunda.zeebe.engine.state.appliers.PolicyUpdateChunkAppendedApplier;
import io.camunda.zeebe.engine.state.appliers.PolicyUpdateFailedApplier;
import io.camunda.zeebe.engine.state.immutable.ScheduledTaskState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.policyupdate.PolicyUpdateRecord;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.intent.PolicyUpdateIntent;
import io.camunda.zeebe.stream.api.FollowUpCommandMetadata;
import io.camunda.zeebe.stream.api.scheduling.TaskResult;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The change set handler starts over once the engine discards the update it wrote. Runs the real
 * handler against the real state and appliers, with the discarding record built the way the policy
 * update processors build it, as the handler test only runs against fakes of the state.
 */
@ExtendWith(ProcessingStateExtension.class)
final class PolicyChangeSetHandlerDiscardTest {

  /** Injected by {@link ProcessingStateExtension} */
  private MutableProcessingState processingState;

  private final InMemoryHub hub = new InMemoryHub();
  private final List<PolicyUpdateRecord> written = new ArrayList<>();
  private final List<ApplyReportV1> reports = new ArrayList<>();
  private FanoutInbox inbox;
  private HubEventHandler.Task task;

  @BeforeEach
  void startTask() {
    final var state = mock(ScheduledTaskState.class);
    when(state.getHubEventState()).thenReturn(processingState.getHubEventState());
    when(state.getPolicyUpdateState()).thenReturn(processingState.getPolicyUpdateState());
    final var handler = PolicyChangeSetHandler.create(state);

    hub.send(1, delta(UUID.randomUUID().toString(), 1, noUpserts()));
    inbox = hub.inbox();
    inbox.start(new ClientState(0, null));
    task = handler.start((PolicyChangeSetEvent) inbox.peek().orElseThrow().event());
  }

  @AfterEach
  void closeInbox() {
    inbox.close();
  }

  @ParameterizedTest
  @EnumSource(
      value = PolicyUpdateIntent.class,
      names = {"FAILED", "CANCELED"})
  void shouldWriteTheChangeSetAgainOnceTheEngineDiscardedTheUpdateItWrote(
      final PolicyUpdateIntent discarding) {
    // given the engine appended the update the handler wrote, and then discarded it
    step();
    assertThat(written).hasSize(1);
    new PolicyUpdateChunkAppendedApplier(
            processingState.getPolicyUpdateState(), processingState.getHubEventState())
        .applyState(1L, written.getFirst());
    discard(discarding);

    // when
    step();
    step();

    // then
    assertThat(written)
        .extracting(PolicyUpdateRecord::getUpdateId)
        .hasSize(2)
        .doesNotHaveDuplicates();
    assertThat(reports).isEmpty();
  }

  /** Applies the event that discards the open update, as the policy update processors write it. */
  private void discard(final PolicyUpdateIntent discarding) {
    final var openUpdate = processingState.getPolicyUpdateState().getOpenUpdate().orElseThrow();
    final var event =
        PolicyUpdateRecords.withoutPolicyData(openUpdate.getUpdate(), 0)
            .setErrorMessage("discarded by the engine");
    switch (discarding) {
      case FAILED ->
          new PolicyUpdateFailedApplier(
                  processingState.getPolicyUpdateState(), processingState.getHubEventState())
              .applyState(2L, event);
      case CANCELED ->
          new PolicyUpdateCanceledApplier(
                  processingState.getPolicyUpdateState(), processingState.getHubEventState())
              .applyState(2L, event);
      default -> throw new IllegalArgumentException("Expected FAILED or CANCELED");
    }
  }

  private void step() {
    task.step(new RecordingResultBuilder()).ifPresent(reports::add);
  }

  /** A batch that holds every command; it adds the chunks to {@link #written}. */
  private final class RecordingResultBuilder implements TaskResultBuilder {

    @Override
    public boolean appendCommandRecord(
        final long key,
        final Intent intent,
        final UnifiedRecordValue value,
        final FollowUpCommandMetadata metadata) {
      assertThat(intent).isEqualTo(PolicyUpdateIntent.APPEND_CHUNK);
      written.add((PolicyUpdateRecord) value);
      return true;
    }

    @Override
    public boolean canAppendRecords(
        final List<? extends UnifiedRecordValue> value, final FollowUpCommandMetadata metadata) {
      return true;
    }

    @Override
    public TaskResult build() {
      throw new UnsupportedOperationException("The handler never builds the result");
    }
  }
}
