/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.scheduler.startup;

import static io.camunda.zeebe.scheduler.testing.TestActorFuture.completedFuture;
import static io.camunda.zeebe.scheduler.testing.TestActorFuture.failedFuture;
import static java.util.Collections.singletonList;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.scheduler.ConcurrencyControl;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@SuppressWarnings({"rawtypes", "unchecked"})
class StartupProcessTest {

  private static final Logger LOGGER = LoggerFactory.getLogger(StartupProcessTest.class);

  private static final Object STARTUP_CONTEXT =
      new Object() {
        @Override
        public String toString() {
          return "startupContext";
        }
      };

  private static final Object SHUTDOWN_CONTEXT =
      new Object() {
        @Override
        public String toString() {
          return "shutdownContext";
        }
      };

  private static final ConcurrencyControl TEST_CONCURRENCY_CONTROL = new TestConcurrencyControl();

  private static final class InterruptibleStartupStep implements StartupStep<Object> {

    private volatile boolean shutdownCalled = false;

    @Override
    public String getName() {
      return "InterruptibleStartupStep";
    }

    @Override
    public ActorFuture<Object> startup(final Object o) {
      // Return a future that never completes on its own - it will be completed exceptionally
      // when the step is interrupted by the shutdown process
      return new TestActorFuture<>();
    }

    @Override
    public ActorFuture<Object> shutdown(final Object o) {
      shutdownCalled = true;
      return completedFuture(o);
    }

    @Override
    public boolean isInterruptible() {
      return true;
    }
  }

  @Nested
  class MainUseCase {

    private static final String INPUT_STEP1 = "inputStep1";
    private static final String INPUT_STEP2 = "inputStep2";
    private static final String RESULT_STEP1 = "resultStep1";
    private static final String RESULT_STEP2 = "resultStep2";

    private final Exception testException1 = new Exception("TEST_EXCEPTION1");
    private final Exception testException2 = new Exception("TEST_EXCEPTION1");

    private StartupStep mockStep1;
    private StartupStep mockStep2;

    @BeforeEach
    void setup() {
      mockStep1 = mock(StartupStep.class);
      mockStep2 = mock(StartupStep.class);

      when(mockStep1.getName()).thenReturn("step1");
      when(mockStep2.getName()).thenReturn("step2");
    }

    @Test
    void shouldCallStartupStepsInOrder() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      // when
      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // then
      final var invocationRecorder = inOrder(mockStep1, mockStep2);
      invocationRecorder.verify(mockStep1).startup(STARTUP_CONTEXT);
      invocationRecorder.verify(mockStep2).startup(STARTUP_CONTEXT);
    }

    @Test
    void shouldCallShutdownStepsInReverseOrder() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep1.shutdown(SHUTDOWN_CONTEXT)).thenReturn(completedFuture(SHUTDOWN_CONTEXT));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep2.shutdown(SHUTDOWN_CONTEXT)).thenReturn(completedFuture(SHUTDOWN_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // when
      sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT).join();

      // then
      final var invocationRecorder = inOrder(mockStep1, mockStep2);
      invocationRecorder.verify(mockStep2).shutdown(SHUTDOWN_CONTEXT);
      invocationRecorder.verify(mockStep1).shutdown(SHUTDOWN_CONTEXT);
    }

    @Test
    void shouldCallSubsequentStartupStepWithResultOfPreviousStep() {
      // given
      when(mockStep1.startup(INPUT_STEP1)).thenReturn(completedFuture(RESULT_STEP1));
      when(mockStep2.startup(RESULT_STEP1)).thenReturn(completedFuture(RESULT_STEP2));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      // when
      final var actualResult = sut.startup(TEST_CONCURRENCY_CONTROL, INPUT_STEP1).join();

      // then
      final var invocationRecorder = inOrder(mockStep1, mockStep2);
      invocationRecorder.verify(mockStep1).startup(INPUT_STEP1);
      invocationRecorder.verify(mockStep2).startup(RESULT_STEP1);

      assertThat(actualResult).isSameAs(RESULT_STEP2);
    }

    @Test
    void shouldCallSubsequentShutdownStepWithResultOfPreviousStep() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      when(mockStep2.shutdown(INPUT_STEP2)).thenReturn(completedFuture(RESULT_STEP2));
      when(mockStep1.shutdown(RESULT_STEP2)).thenReturn(completedFuture(RESULT_STEP1));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // when
      final var actualResult = sut.shutdown(TEST_CONCURRENCY_CONTROL, INPUT_STEP2).join();

      // then
      final var invocationRecorder = inOrder(mockStep1, mockStep2);
      invocationRecorder.verify(mockStep2).shutdown(INPUT_STEP2);
      invocationRecorder.verify(mockStep1).shutdown(RESULT_STEP2);

      assertThat(actualResult).isSameAs(RESULT_STEP1);
    }

    @Test
    void shouldAbortStartupIfOneStepThrewAnException() {
      // given
      final var testException = new Exception("TEST_EXCEPTION");

      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(failedFuture(testException));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      // when
      final var actualResult = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);

      // then
      verify(mockStep2, never()).startup(STARTUP_CONTEXT);

      assertThat(actualResult.isCompletedExceptionally()).isTrue();

      assertThatThrownBy(actualResult::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessException.class);
    }

    @Test
    void shouldContinueShutdownEvenIfStepsThrowExceptions() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      when(mockStep1.shutdown(SHUTDOWN_CONTEXT)).thenReturn(failedFuture(testException1));
      when(mockStep2.shutdown(SHUTDOWN_CONTEXT)).thenReturn(failedFuture(testException2));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // when
      final var actualResult = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // then
      verify(mockStep2).shutdown(SHUTDOWN_CONTEXT);
      verify(mockStep1).shutdown(SHUTDOWN_CONTEXT);

      assertThat(actualResult.isCompletedExceptionally()).isTrue();

      assertThatThrownBy(actualResult::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessException.class);
    }

    /**
     * A step is meant to report failure through the future it returns, but the process must not
     * depend on it doing so. A step that throws before returning a future used to let the throw
     * escape to the driving actor, leaving the startup future uncompleted forever: everything
     * awaiting it waited forever, the steps that had started were never torn down, and the
     * half-started object could no longer be shut down at all. Asserted for any step rather than
     * for the ones that were found doing it.
     */
    @Test
    void shouldAbortStartupIfOneStepThrowsInsteadOfReturningAFailedFuture() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenThrow(new RuntimeException("TEST_EXCEPTION"));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      // when
      final var actualResult = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);

      // then
      verify(mockStep2, never()).startup(STARTUP_CONTEXT);

      assertThat(actualResult.isCompletedExceptionally()).isTrue();

      assertThatThrownBy(actualResult::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessException.class);
    }

    /**
     * The shutdown counterpart: a step that throws instead of returning a failed future must not
     * stop the steps below it from being torn down, and must not strand the shutdown future.
     */
    @Test
    void shouldContinueShutdownIfOneStepThrowsInsteadOfReturningAFailedFuture() {
      // given
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));
      when(mockStep2.startup(STARTUP_CONTEXT)).thenReturn(completedFuture(STARTUP_CONTEXT));

      when(mockStep1.shutdown(SHUTDOWN_CONTEXT)).thenReturn(completedFuture(SHUTDOWN_CONTEXT));
      when(mockStep2.shutdown(SHUTDOWN_CONTEXT)).thenThrow(new RuntimeException("TEST_EXCEPTION"));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));

      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // when
      final var actualResult = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // then - the step below the throwing one is still torn down
      verify(mockStep2).shutdown(SHUTDOWN_CONTEXT);
      verify(mockStep1).shutdown(SHUTDOWN_CONTEXT);

      assertThat(actualResult.isCompletedExceptionally()).isTrue();

      assertThatThrownBy(actualResult::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessException.class);
    }

    @Test
    void shouldAbortOngoingStartupWhenShutdownIsCalled() {
      // given
      final var step1CountdownLatch = new CountDownLatch(1);
      final var step1 = new WaitingStartupStep(step1CountdownLatch, false);

      final var sut = new StartupProcess<>(List.of(step1, mockStep2));

      // when
      final var startupFuture = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);
      final var shutdownFuture = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      step1CountdownLatch.countDown();

      // then
      verifyNoInteractions(mockStep2);

      await().until(startupFuture::isDone);
      await().until(shutdownFuture::isDone);

      assertThat(startupFuture.isCompletedExceptionally()).isTrue();
      assertThat(shutdownFuture.join()).isSameAs(SHUTDOWN_CONTEXT);
    }

    @Test
    void shouldInterruptOngoingStartupStepWhenShutdownIsCalledAndStepIsInterruptible() {
      // given
      final var step1 = new InterruptibleStartupStep();

      final var sut = new StartupProcess<>(List.of(step1, mockStep2));

      // when
      final var startupFuture = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);
      // shutdown before the step is completed - this will interrupt the step
      final var shutdownFuture = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // then
      verifyNoInteractions(mockStep2);

      await().until(startupFuture::isDone);
      await().until(shutdownFuture::isDone);

      assertThat(startupFuture.isCompletedExceptionally()).isTrue();
      // callers treat a StartupProcessShutdownException as an abort, not as a failed startup
      assertThatThrownBy(startupFuture::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessShutdownException.class)
          .hasCauseInstanceOf(InterruptedException.class);

      assertThat(shutdownFuture.join()).isSameAs(SHUTDOWN_CONTEXT);

      // verify that the step was interrupted
      assertThat(step1.shutdownCalled).isTrue();
    }

    @Test
    void shouldReportStepFailureWhenNonInterruptibleStepFailsDuringShutdown() {
      // given
      final var stepFuture = new TestActorFuture<Object>();
      when(mockStep1.getName()).thenReturn("NonInterruptibleStep");
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(stepFuture);
      when(mockStep1.shutdown(any())).thenReturn(completedFuture(SHUTDOWN_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));
      final var startupFuture = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);
      final var shutdownFuture = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // when
      stepFuture.completeExceptionally(testException1);

      // then
      assertStartupFailedWith(startupFuture, testException1);
      assertThat(shutdownFuture.join()).isSameAs(SHUTDOWN_CONTEXT);
    }

    @Test
    void shouldReportStepFailureWhenInterruptFailsAndStepFailsLater() {
      // given
      final var stepFuture = spy(new TestActorFuture<Object>());
      doThrow(new IllegalStateException("interrupt failed"))
          .doCallRealMethod()
          .when(stepFuture)
          .completeExceptionally(any(Throwable.class));
      when(mockStep1.getName()).thenReturn("InterruptibleStep");
      when(mockStep1.isInterruptible()).thenReturn(true);
      when(mockStep1.startup(STARTUP_CONTEXT)).thenReturn(stepFuture);
      when(mockStep1.shutdown(any())).thenReturn(completedFuture(SHUTDOWN_CONTEXT));

      final var sut = new StartupProcess<>(List.of(mockStep1, mockStep2));
      final var startupFuture = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);
      final var shutdownFuture = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // when
      // the same type as the interruption, but the step created it
      final var stepError = new InterruptedException("step failed");
      stepFuture.completeExceptionally(stepError);

      // then
      assertStartupFailedWith(startupFuture, stepError);
      assertThat(shutdownFuture.join()).isSameAs(SHUTDOWN_CONTEXT);
    }

    private static void assertStartupFailedWith(
        final ActorFuture<?> startupFuture, final Throwable stepError) {
      assertThatThrownBy(startupFuture::join)
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(StartupProcessException.class)
          .satisfies(
              error ->
                  assertThat(error.getSuppressed())
                      .singleElement()
                      .extracting(Throwable::getCause)
                      .isSameAs(stepError));
    }
  }

  @Nested
  class IllegalStatesAndArguments {

    @Test
    void shouldThrowNPEWhenCalledWithNoSteps() {
      // when + then
      assertThatThrownBy(() -> new StartupProcess<>(null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    void shouldThrowNPEWhenCalledWithNoLogger() {
      // when + then
      assertThatThrownBy(() -> new StartupProcess<>(null, Collections.emptyList()))
          .isInstanceOf(NullPointerException.class);
    }

    @Test
    void shouldThrowIllegalStateIfStartupIsCalledMoreThanOnce() {
      // given
      final var sut = new StartupProcess<>(Collections.emptyList());

      // when + then
      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      assertThatThrownBy(() -> sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT))
          .isInstanceOf(IllegalStateException.class)
          .hasMessage("startup(...) must only be called once");
    }

    @Test
    void shouldPerformShutdownOnlyOnceIfShutdownIsCalledMultipleTimes() {
      // given
      final var step = new InvocationCountingStartupStep();
      final var sut = new StartupProcess<>(singletonList(step));

      // when
      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();
      sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT).join();
      sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT).join();

      // then
      assertThat(step.getShutdownInvocationCounter()).isEqualTo(1);
    }
  }

  @Nested
  class EmptyList {

    private final StartupProcess<Object> sut = new StartupProcess<>(Collections.emptyList());

    @Test
    void shouldReturnContextImmediatelyOnStartup() {
      // when
      final var startupFuture = sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT);

      // then
      assertThat(startupFuture.join()).isSameAs(STARTUP_CONTEXT);
    }

    @Test
    void shouldReturnContextImmediatelyOnShutdown() {
      // given
      sut.startup(TEST_CONCURRENCY_CONTROL, STARTUP_CONTEXT).join();

      // when
      final var shutdownFuture = sut.shutdown(TEST_CONCURRENCY_CONTROL, SHUTDOWN_CONTEXT);

      // then
      assertThat(shutdownFuture.join()).isSameAs(SHUTDOWN_CONTEXT);
    }
  }

  private final class WaitingStartupStep implements StartupStep<Object> {

    private final CountDownLatch startupCountdownLatch;
    private final boolean completeWithException;

    WaitingStartupStep(
        final CountDownLatch startupCountdownLatch, final boolean completeWithException) {
      this.startupCountdownLatch = startupCountdownLatch;
      this.completeWithException = completeWithException;
    }

    @Override
    public String getName() {
      return "WaitingStartupStep";
    }

    @Override
    public ActorFuture<Object> startup(final Object o) {
      final var startupFuture = new TestActorFuture<>();
      final var startupThread =
          new Thread(
              () -> {
                try {
                  startupCountdownLatch.await();
                } catch (final InterruptedException e) {
                  LOGGER.error(e.getMessage(), e);
                } finally {
                  if (!completeWithException) {
                    startupFuture.complete(o);
                  } else {
                    startupFuture.completeExceptionally(new Throwable("completed exceptionally"));
                  }
                }
              });
      startupThread.start();
      return startupFuture;
    }

    @Override
    public ActorFuture<Object> shutdown(final Object o) {
      return completedFuture(o);
    }
  }

  private final class InvocationCountingStartupStep implements StartupStep<Object> {

    private int startupInvocationCounter = 0;
    private int shutdownInvocationCounter = 0;

    int getStartupInvocationCounter() {
      return startupInvocationCounter;
    }

    int getShutdownInvocationCounter() {
      return shutdownInvocationCounter;
    }

    @Override
    public String getName() {
      return "InvocationCountingStartupStep";
    }

    @Override
    public ActorFuture<Object> startup(final Object o) {
      startupInvocationCounter++;
      return completedFuture(o);
    }

    @Override
    public ActorFuture<Object> shutdown(final Object o) {
      shutdownInvocationCounter++;
      return completedFuture(o);
    }
  }
}
