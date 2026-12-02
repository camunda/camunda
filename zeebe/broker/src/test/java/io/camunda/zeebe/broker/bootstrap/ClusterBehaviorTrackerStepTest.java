/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.tracker.api.ClusterBehaviorTracker;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

class ClusterBehaviorTrackerStepTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);
  private MockBrokerStartupContext testBrokerStartupContext;
  private final TestConcurrencyControl spyConcurrencyControl = spy(new TestConcurrencyControl());

  private final ClusterBehaviorTrackerStep sut = new ClusterBehaviorTrackerStep();

  @BeforeEach
  void setUp() {
    testBrokerStartupContext = new MockBrokerStartupContext();
    testBrokerStartupContext.setConcurrencyControl(spyConcurrencyControl);
  }

  @Test
  void shouldHaveDescriptiveName() {
    // when
    final var actual = sut.getName();

    // then
    assertThat(actual).isEqualTo("Cluster Behavior Tracker");
  }

  @Nested
  class StartupBehavior {

    private ActorFuture<BrokerStartupContext> startupFuture;

    @BeforeEach
    void setUp() {
      testBrokerStartupContext.setClusterBehaviorTracker(null);
      startupFuture = spyConcurrencyControl.createFuture();
      when(spyConcurrencyControl.<BrokerStartupContext>createFuture()).thenReturn(startupFuture);
    }

    @Test
    void shouldCompleteFuture() {
      // when
      final var result = sut.startup(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }

    @Test
    void shouldSupportEveryCapabilityOfTheCatalog() {
      // when
      sut.startup(testBrokerStartupContext);
      await().until(startupFuture::isDone);

      // then
      final var tracker = testBrokerStartupContext.getClusterBehaviorTracker();
      assertThat(tracker).isNotNull();
      assertThat(tracker.supported())
          .isEqualTo(
              ClusterBehavior.of(ClusterBehavior.UNKNOWN_VERSION, CapabilityCatalog.values()));
    }

    @Test
    void shouldUseTheBinaryVersionAsBehaviorVersion() {
      // given
      final var binaryVersion = VersionUtil.getSemanticVersion().orElseThrow().withoutPreRelease();

      // when
      sut.startup(testBrokerStartupContext);
      await().until(startupFuture::isDone);

      // then
      final var tracker = testBrokerStartupContext.getClusterBehaviorTracker();
      assertThat(tracker.supported().behaviorVersion()).isEqualTo(binaryVersion);
    }

    @Test
    void shouldUseOverriddenVersionAsBehaviorVersion() {
      // given
      try (final var versionUtil = mockStatic(VersionUtil.class, CALLS_REAL_METHODS)) {
        versionUtil.when(VersionUtil::getVersion).thenReturn("9.1.2-alpha1");

        // when
        sut.startup(testBrokerStartupContext);
        await().until(startupFuture::isDone);
      }

      // then
      final var tracker = testBrokerStartupContext.getClusterBehaviorTracker();
      assertThat(tracker.supported().behaviorVersion())
          .isEqualTo(new SemanticVersion(9, 1, 2, null, null));
    }

    @Test
    void shouldFallBackToUnknownVersionWhenVersionCannotBeParsed() {
      // given
      try (final var versionUtil = mockStatic(VersionUtil.class, CALLS_REAL_METHODS)) {
        versionUtil.when(VersionUtil::getVersion).thenReturn("development");

        // when
        sut.startup(testBrokerStartupContext);
        await().until(startupFuture::isDone);
      }

      // then
      final var tracker = testBrokerStartupContext.getClusterBehaviorTracker();
      assertThat(tracker.supported().behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    }

    @Test
    void shouldNotEnableAnyCapability() {
      // when
      sut.startup(testBrokerStartupContext);
      await().until(startupFuture::isDone);

      // then
      final var tracker = testBrokerStartupContext.getClusterBehaviorTracker();
      assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
      // equals ignores the behavior version, so this tells the empty set apart from the supported
      // set while the catalog has no entries
      assertThat(tracker.enabled().behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    }
  }

  @Nested
  class ShutdownBehavior {

    private ActorFuture<BrokerStartupContext> shutdownFuture;

    @BeforeEach
    void setUp() {
      testBrokerStartupContext.setClusterBehaviorTracker(mock(ClusterBehaviorTracker.class));
      shutdownFuture = spyConcurrencyControl.createFuture();
      when(spyConcurrencyControl.<BrokerStartupContext>createFuture()).thenReturn(shutdownFuture);
    }

    @Test
    void shouldRemoveTracker() {
      // when
      sut.shutdown(testBrokerStartupContext);
      await().until(shutdownFuture::isDone);

      // then
      assertThat(testBrokerStartupContext.getClusterBehaviorTracker()).isNull();
    }

    @Test
    void shouldCompleteFuture() {
      // when
      final var result = sut.shutdown(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }
  }
}
