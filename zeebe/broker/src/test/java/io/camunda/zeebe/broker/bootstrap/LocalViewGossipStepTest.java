/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static io.camunda.zeebe.clusterbehavior.gossip.ClusterBehaviorGossipKeys.VIEW;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.cluster.gossip.Subscription;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class LocalViewGossipStepTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);
  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);
  private static final ClusterBehavior LOCAL_VIEW = ClusterBehavior.ofOrdinals(VERSION, 0, 3);

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(1, 1, null);

  @TempDir private Path dataDirectory;

  private final MockBrokerStartupContext testBrokerStartupContext = new MockBrokerStartupContext();
  private final ClusterGossiper gossiper = testBrokerStartupContext.getClusterGossiper();
  private final Subscription subscription = mock(Subscription.class);
  private final LocalViewGossipStep sut = new LocalViewGossipStep();
  private LocalViewTracker tracker;

  @BeforeEach
  void setUp() throws IOException {
    new LocalViewFile(dataDirectory).write(LOCAL_VIEW);
    tracker =
        new LocalViewTracker(
            ClusterBehavior.ofOrdinals(VERSION, 0, 1, 2, 3), new LocalViewFile(dataDirectory));
    assertThat(actorScheduler.get().submitActor(tracker)).succeedsWithin(TIME_OUT);

    testBrokerStartupContext.setClusterBehaviorTracker(tracker);
    testBrokerStartupContext.setConcurrencyControl(new TestConcurrencyControl());
    testBrokerStartupContext.setActorSchedulingService(actorScheduler.get());
    when(gossiper.subscribe(eq(VIEW), any(), any())).thenReturn(subscription);
  }

  @AfterEach
  void tearDown() {
    assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);
    assertThat(tracker.closeAsync()).succeedsWithin(TIME_OUT);
  }

  @Test
  void shouldHaveDescriptiveName() {
    // when
    final var actual = sut.getName();

    // then
    assertThat(actual).isEqualTo("Local View Gossip");
  }

  @Nested
  class StartupBehavior {

    @Test
    void shouldCompleteFuture() {
      // when
      final var result = sut.startup(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }

    @Test
    void shouldShareTheLocalViewThroughTheGossiper() {
      // when
      assertThat(sut.startup(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // then
      verify(gossiper).put(VIEW, LOCAL_VIEW);
    }

    @Test
    void shouldFailWhenTheGossipCannotBeStarted() {
      // given
      final var failure = new RuntimeException("expected failure");
      final var actorSchedulingService = mock(ActorSchedulingService.class);
      when(actorSchedulingService.submitActor(any()))
          .thenReturn(CompletableActorFuture.completedExceptionally(failure));
      testBrokerStartupContext.setActorSchedulingService(actorSchedulingService);

      // when
      final var result = sut.startup(testBrokerStartupContext);

      // then
      assertThat(result).failsWithin(TIME_OUT).withThrowableThat().havingCause().isSameAs(failure);
    }
  }

  @Nested
  class ShutdownBehavior {

    @Test
    void shouldCompleteFuture() {
      // given
      assertThat(sut.startup(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // when
      final var result = sut.shutdown(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }

    @Test
    void shouldStopReceivingTheViewsOfTheOtherMembers() {
      // given
      assertThat(sut.startup(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // when
      assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // then
      verify(subscription).close();
    }

    @Test
    void shouldCompleteWhenTheGossipWasNotStarted() {
      // when
      final var result = sut.shutdown(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }
  }
}
