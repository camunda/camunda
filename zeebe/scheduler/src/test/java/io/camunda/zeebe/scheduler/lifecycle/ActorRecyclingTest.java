/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoMoreInteractions;

import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerRule;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.Rule;
import org.junit.Test;

public final class ActorRecyclingTest {
  @Rule
  public final ControlledActorSchedulerRule schedulerRule = new ControlledActorSchedulerRule();

  @Test
  public void shouldNotPerformFullLifecycleAfterRecycle() {
    // given
    final LifecycleRecordingActor actor = new LifecycleRecordingActor();
    schedulerRule.submitActor(actor);
    actor.closeAsync();
    schedulerRule.workUntilDone();
    actor.phases.clear();

    // when
    final ThrowingCallable throwsOnExecute = () -> schedulerRule.submitActor(actor);

    // then
    assertThatThrownBy(throwsOnExecute)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ActorTask cannot be scheduled again!");
    assertThat(actor.phases).isEmpty();
  }

  @Test
  public void shouldRejectReschedulingClosedTask() {
    // given
    final LifecycleRecordingActor actor = new LifecycleRecordingActor();
    schedulerRule.submitActor(actor);
    actor.closeAsync();
    schedulerRule.workUntilDone();

    // when + then
    assertThatThrownBy(() -> schedulerRule.submitActor(actor))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ActorTask cannot be scheduled again!");
  }

  @Test
  public void shouldNotAllowMultipleActorSubmit() {
    // given
    final LifecycleRecordingActor actor =
        new LifecycleRecordingActor() {
          @Override
          public void onActorCloseRequested() {
            blockPhase();
          }
        };
    schedulerRule.submitActor(actor);

    // when
    final ThrowingCallable throwsOnExecute = () -> schedulerRule.submitActor(actor);

    // then expect
    assertThatThrownBy(throwsOnExecute)
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ActorTask cannot be scheduled again!");
  }

  @Test
  public void shouldNotExecutePreviouslySubmittedJobs() throws Exception {
    // given
    final Runnable action = mock(Runnable.class);
    final CompletableActorFuture<Void> future = new CompletableActorFuture<>();
    final LifecycleRecordingActor actor =
        new LifecycleRecordingActor() {
          @Override
          public void onActorCloseRequested() {
            blockPhase(future);
          }
        };
    schedulerRule.submitActor(actor);

    // when closed
    actor.closeAsync();
    schedulerRule.workUntilDone();
    actor.control().run(action); // submit during close requested phase

    future.complete(null); // allow the actor to close
    schedulerRule.workUntilDone();

    // then
    assertThatThrownBy(() -> schedulerRule.submitActor(actor))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("ActorTask cannot be scheduled again!");
    verifyNoMoreInteractions(action);
  }
}
