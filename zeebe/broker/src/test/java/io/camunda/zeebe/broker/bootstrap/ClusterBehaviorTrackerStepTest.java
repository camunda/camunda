/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.scheduler.ActorSchedulingService;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NotDirectoryException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

class ClusterBehaviorTrackerStepTest {
  private static final Duration TIME_OUT = Duration.ofSeconds(10);
  private static final SemanticVersion VERSION = new SemanticVersion(8, 12, 3, null, null);

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(1, 1, null);

  @TempDir private Path dataDirectory;

  private final MockBrokerStartupContext testBrokerStartupContext = new MockBrokerStartupContext();
  private final ClusterBehaviorTrackerStep sut = new ClusterBehaviorTrackerStep();

  @BeforeEach
  void setUp() {
    testBrokerStartupContext.setBrokerConfiguration(new BrokerCfg());
    useDataDirectory(dataDirectory);
    testBrokerStartupContext.setConcurrencyControl(new TestConcurrencyControl());
    testBrokerStartupContext.setActorSchedulingService(actorScheduler.get());
    testBrokerStartupContext.setClusterBehaviorTracker(null);
  }

  @AfterEach
  void tearDown() {
    assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);
  }

  @Test
  void shouldHaveDescriptiveName() {
    // when
    final var actual = sut.getName();

    // then
    assertThat(actual).isEqualTo("Cluster Behavior Tracker");
  }

  @Test
  void shouldKeepAGrownViewAfterARestart() {
    // given
    final var tracker = startTracker();
    tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0, 3));
    assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

    // when
    final var restarted = new ClusterBehaviorTrackerStep();
    assertThat(restarted.startup(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

    // then
    final var enabled = testBrokerStartupContext.getClusterBehaviorTracker().enabled();
    assertThat(enabled).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 3));
    assertThat(restarted.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);
  }

  private LocalViewTracker startTracker() {
    assertThat(sut.startup(testBrokerStartupContext)).succeedsWithin(TIME_OUT);
    assertThat(testBrokerStartupContext.getClusterBehaviorTracker())
        .isInstanceOf(LocalViewTracker.class);
    return (LocalViewTracker) testBrokerStartupContext.getClusterBehaviorTracker();
  }

  private void useDataDirectory(final Path directory) {
    testBrokerStartupContext.getBrokerConfiguration().getData().setDirectory(directory.toString());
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
    void shouldSupportEveryCapabilityOfTheCatalog() {
      // given
      final var binaryVersion = VersionUtil.getSemanticVersion().orElseThrow().withoutPreRelease();

      // when
      final var tracker = startTracker();

      // then
      assertThat(tracker.supported())
          .isEqualTo(ClusterBehavior.of(binaryVersion, CapabilityCatalog.values()));
    }

    @Test
    void shouldUseTheBinaryVersionAsBehaviorVersion() {
      // given
      final var binaryVersion = VersionUtil.getSemanticVersion().orElseThrow().withoutPreRelease();

      // when
      final var tracker = startTracker();

      // then
      assertThat(tracker.supported().behaviorVersion()).isEqualTo(binaryVersion);
    }

    @Test
    void shouldUseOverriddenVersionAsBehaviorVersion() {
      // given
      final LocalViewTracker tracker;
      try (final var versionUtil = mockStatic(VersionUtil.class, CALLS_REAL_METHODS)) {
        versionUtil.when(VersionUtil::getVersion).thenReturn("9.1.2-alpha1");

        // when
        tracker = startTracker();
      }

      // then
      assertThat(tracker.supported().behaviorVersion())
          .isEqualTo(new SemanticVersion(9, 1, 2, null, null));
    }

    @Test
    void shouldFallBackToUnknownVersionWhenVersionCannotBeParsed() {
      // given
      final LocalViewTracker tracker;
      try (final var versionUtil = mockStatic(VersionUtil.class, CALLS_REAL_METHODS)) {
        versionUtil.when(VersionUtil::getVersion).thenReturn("development");

        // when
        tracker = startTracker();
      }

      // then
      assertThat(tracker.supported().behaviorVersion()).isEqualTo(ClusterBehavior.UNKNOWN_VERSION);
    }

    @Test
    void shouldNotEnableAnyCapabilityWhenThereIsNoFile() {
      // when
      final var tracker = startTracker();

      // then
      assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.empty());
    }

    @Test
    void shouldLoadTheViewFromTheDataDirectory() throws IOException {
      // given
      new LocalViewFile(dataDirectory).write(ClusterBehavior.ofOrdinals(VERSION, 0, 3));

      // when
      final var tracker = startTracker();

      // then
      assertThat(tracker.enabled()).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0, 3));
    }

    @Test
    void shouldCreateTheDataDirectoryWhenItIsMissing() {
      // given
      final var missing = dataDirectory.resolve("missing");
      useDataDirectory(missing);

      // when
      final var tracker = startTracker();
      final var grown = new CompletableFuture<ClusterBehavior>();
      tracker.addListener(grown::complete);
      tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));

      // then the tracker can write the view
      assertThat(grown).succeedsWithin(TIME_OUT);
      assertThat(new LocalViewFile(missing).read())
          .isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    }

    @Test
    void shouldFailWhenTheDataDirectoryIsAFile() throws IOException {
      // given
      useDataDirectory(Files.createFile(dataDirectory.resolve("file")));

      // when
      final var result = sut.startup(testBrokerStartupContext);

      // then
      assertThat(result)
          .failsWithin(TIME_OUT)
          .withThrowableThat()
          .havingCause()
          .isInstanceOf(NotDirectoryException.class);
      assertThat(testBrokerStartupContext.getClusterBehaviorTracker()).isNull();
    }

    @Test
    void shouldStartTheTracker() {
      // given
      final var tracker = startTracker();
      final var grown = new CompletableFuture<ClusterBehavior>();
      tracker.addListener(grown::complete);

      // when
      tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));

      // then
      assertThat(grown).succeedsWithin(TIME_OUT).isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    }

    @Test
    void shouldFailWhenTheTrackerCannotBeStarted() {
      // given
      final var failure = new RuntimeException("expected failure");
      final var actorSchedulingService = mock(ActorSchedulingService.class);
      when(actorSchedulingService.submitActor(any(), any()))
          .thenReturn(CompletableActorFuture.completedExceptionally(failure));
      testBrokerStartupContext.setActorSchedulingService(actorSchedulingService);

      // when
      final var result = sut.startup(testBrokerStartupContext);

      // then
      assertThat(result).failsWithin(TIME_OUT).withThrowableThat().havingCause().isSameAs(failure);
      assertThat(testBrokerStartupContext.getClusterBehaviorTracker()).isNull();
    }
  }

  @Nested
  class ShutdownBehavior {

    @Test
    void shouldCompleteFuture() {
      // given
      startTracker();

      // when
      final var result = sut.shutdown(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
    }

    @Test
    void shouldRemoveTracker() {
      // given
      startTracker();

      // when
      assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // then
      assertThat(testBrokerStartupContext.getClusterBehaviorTracker()).isNull();
    }

    @Test
    void shouldCloseTheTracker() {
      // given
      final var tracker = startTracker();

      // when
      assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // then
      assertThat(tracker.isActorClosed()).isTrue();
    }

    @Test
    void shouldApplyTheUpdatesSentBeforeShutdown() {
      // given
      final var tracker = startTracker();
      tracker.update(ClusterBehavior.ofOrdinals(VERSION, 0));

      // when
      assertThat(sut.shutdown(testBrokerStartupContext)).succeedsWithin(TIME_OUT);

      // then
      assertThat(new LocalViewFile(dataDirectory).read())
          .isEqualTo(ClusterBehavior.ofOrdinals(VERSION, 0));
    }

    @Test
    void shouldCompleteWhenTheTrackerWasNotStarted() {
      // when
      final var result = sut.shutdown(testBrokerStartupContext);

      // then
      assertThat(result).succeedsWithin(TIME_OUT).isSameAs(testBrokerStartupContext);
      assertThat(testBrokerStartupContext.getClusterBehaviorTracker()).isNull();
    }
  }
}
