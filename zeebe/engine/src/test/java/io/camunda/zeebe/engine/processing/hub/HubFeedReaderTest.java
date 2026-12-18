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
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import io.camunda.fanout.client.FanoutInbox;
import io.camunda.fanout.client.PolicyChangeSetEvent;
import io.camunda.fanout.client.port.ClientState;
import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.zeebe.stream.api.scheduling.TaskResultBuilder;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Runs the reader step by step against the in-memory feed, with a handler whose tasks make the
 * progress that a test scripts. It covers what the reader does for every event type: taking the
 * next delivery, answering it with the report of its task, and handling it again.
 */
final class HubFeedReaderTest {

  private final InMemoryHub hub = new InMemoryHub();
  private final ScriptedHandler handler = new ScriptedHandler();
  private final HubFeedReader reader = new HubFeedReader(handler);
  private @Nullable FanoutInbox inbox;

  @AfterEach
  void closeInbox() {
    if (inbox != null) {
      inbox.close();
    }
  }

  @Test
  void shouldWaitWhileNothingIsDelivered() {
    // when
    final var next = step();

    // then
    assertThat(next).isEqualTo(HubFeedReader.IDLE_INTERVAL);
    assertThat(handler.started).isEmpty();
  }

  @Test
  void shouldAcknowledgeAManagementStatusAndHandTheNextChangeSetToItsHandler() {
    // given
    hub.sendStatus(1);
    hub.send(2, delta(noUpserts(), noDeletions()));

    // when
    step();
    step();

    // then
    assertThat(hub.acknowledged()).containsExactly(1L);
    assertThat(handler.started).containsExactly(2L);
    assertThat(hub.reports()).isEmpty();
  }

  @Test
  void shouldRunTheTaskOfAChangeSetUntilItAnswersAndThenTakeTheNextEvent() {
    // given
    hub.send(1, delta(noUpserts(), noDeletions()));
    hub.sendStatus(2);
    handler.script.add(Optional.empty());
    handler.script.add(Optional.of(applied(1)));

    // when
    final var next = List.of(step(), step(), step(), step());

    // then the task runs until it answers; then the reader takes the next event, each step after
    // the working interval
    assertThat(next).containsOnly(HubFeedReader.WORKING_INTERVAL);
    assertThat(hub.reports()).containsExactly(applied(1));
    assertThat(hub.acknowledged()).containsExactly(2L);
  }

  @Test
  void shouldAnswerAManagementStatusWithoutAReportBeforeAnyChangeSet() {
    // given
    hub.sendStatus(1);

    // when
    step();

    // then
    assertThat(reader.answered()).contains(new ClientState(1, null));
    assertThat(hub.acknowledged()).containsExactly(1L);
  }

  @Test
  void shouldRememberTheLastAnsweredEventWithTheLastReport() {
    // given a change set that is answered
    hub.send(1, delta(noUpserts(), noDeletions()));
    handler.script.add(Optional.of(applied(1)));
    step();
    step();

    // when a management status follows
    hub.sendStatus(2);
    step();

    // then the reader answered the status last, and the change set was its last report
    assertThat(reader.answered()).contains(new ClientState(2, applied(1)));
  }

  @Test
  void shouldHandleTheCurrentChangeSetAgainFromANewInboxAfterAReset() {
    // given a change set whose task is running
    hub.send(1, delta(noUpserts(), noDeletions()));
    step();
    step();

    // when processing resumes with a new inbox
    reopenInbox();
    step();

    // then a new task handles the change set, which is not answered yet
    assertThat(handler.started).containsExactly(1L, 1L);
    assertThat(hub.reports()).isEmpty();
  }

  @Test
  void shouldHandleTheSameDeliveryAgainOnTheSameInboxAfterAFailedStep() {
    // given a change set whose task fails, as a cycle of the scheduler can
    hub.send(1, delta(noUpserts(), noDeletions()));
    step();
    handler.failNextStep = true;
    assertThatThrownBy(this::step).isInstanceOf(IllegalStateException.class);

    // when the scheduler resets the reader, and keeps its inbox
    reader.reset();
    handler.script.add(Optional.of(applied(1)));
    step();
    step();

    // then the inbox delivers the unanswered change set again, and a new task answers it
    assertThat(handler.started).containsExactly(1L, 1L);
    assertThat(hub.reports()).containsExactly(applied(1));
  }

  private Duration step() {
    if (inbox == null) {
      inbox = hub.inbox();
      inbox.start(new ClientState(0, null));
    }
    return reader.step(mock(TaskResultBuilder.class), inbox);
  }

  /** As the scheduler does once processing resumes. */
  private void reopenInbox() {
    if (inbox != null) {
      inbox.close();
      inbox = null;
    }
    reader.reset();
  }

  private static ApplyReportV1 applied(final long seqNo) {
    return new ApplyReportV1(seqNo, ApplyResult.APPLIED, null, LifecycleState.MANAGED, "test");
  }

  /**
   * Records which change sets it was given. Its tasks make the scripted progress, in order across
   * all tasks, and stay pending once the script is used up.
   */
  private static final class ScriptedHandler implements HubEventHandler<PolicyChangeSetEvent> {

    private final List<Long> started = new ArrayList<>();
    private final Queue<Optional<ApplyReportV1>> script = new ArrayDeque<>();
    private boolean failNextStep;

    @Override
    public Task start(final PolicyChangeSetEvent event) {
      started.add(event.sequence());
      return resultBuilder -> {
        if (failNextStep) {
          failNextStep = false;
          throw new IllegalStateException("The task failed");
        }
        final var next = script.poll();
        return next != null ? next : Optional.empty();
      };
    }
  }
}
