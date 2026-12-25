/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.bootstrap;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.broker.system.monitoring.HealthTreeMetrics;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewTracker;
import io.camunda.zeebe.scheduler.testing.ActorSchedulerExtension;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.camunda.zeebe.util.SemanticVersion;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;

final class ClusterBehaviorCheckStepTest {

  private static final Duration TIME_OUT = Duration.ofSeconds(10);
  private static final SemanticVersion BINARY_VERSION = new SemanticVersion(8, 11, 2, null, null);
  private static final SemanticVersion VIEW_VERSION = new SemanticVersion(8, 12, 0, null, null);
  private static final ClusterBehavior SUPPORTED =
      ClusterBehavior.ofOrdinals(BINARY_VERSION, 0, 1, 2);
  private static final ClusterBehavior UNSUPPORTED_VIEW =
      ClusterBehavior.ofOrdinals(VIEW_VERSION, 0, 1, 3, 7);

  @RegisterExtension
  private final ActorSchedulerExtension actorScheduler = new ActorSchedulerExtension(1, 1, null);

  @TempDir private Path dataDirectory;

  private final MockBrokerStartupContext context = new MockBrokerStartupContext();
  private final BrokerHealthCheckService healthCheckService =
      new BrokerHealthCheckService(
          MemberId.from("0"), new HealthTreeMetrics(new SimpleMeterRegistry()), Set.of());
  private final RecordingAppender recorder = new RecordingAppender();
  private final Logger logger = (Logger) LogManager.getLogger("io.camunda.zeebe.broker.system");
  private final ClusterBehaviorCheckStep sut = new ClusterBehaviorCheckStep();
  private LocalViewTracker tracker;

  @BeforeEach
  void setUp() {
    context.setConcurrencyControl(new TestConcurrencyControl());
    context.setHealthCheckService(healthCheckService);
    tracker = new LocalViewTracker(SUPPORTED, new LocalViewFile(dataDirectory));
    context.setClusterBehaviorTracker(tracker);
    recorder.start();
    logger.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    logger.removeAppender(recorder);
    recorder.stop();
    assertThat(tracker.closeAsync()).succeedsWithin(TIME_OUT);
  }

  @Test
  void shouldPassWhenTheBinarySupportsEveryCapabilityOfTheView() throws IOException {
    // given
    writeView(ClusterBehavior.ofOrdinals(VIEW_VERSION, 0, 2));
    startTracker();

    // when
    final var started = sut.startup(context);

    // then
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(healthCheckService.isRefused()).isFalse();
  }

  @Test
  void shouldPassWhenTheViewHasTheSameCapabilitiesAndAHigherBehaviorVersion() throws IOException {
    // given
    writeView(ClusterBehavior.ofOrdinals(VIEW_VERSION, 0, 1, 2));
    startTracker();

    // when
    final var started = sut.startup(context);

    // then
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(healthCheckService.isRefused()).isFalse();
  }

  @Test
  void shouldPassWithoutAView() {
    // given - a new broker, or a broker of a version without views, has no view file
    startTracker();

    // when
    final var started = sut.startup(context);

    // then
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(healthCheckService.isRefused()).isFalse();
  }

  @Test
  void shouldRefuseWhenTheViewHasACapabilityThatTheBinaryDoesNotSupport() throws IOException {
    // given
    writeView(UNSUPPORTED_VIEW);
    startTracker();

    // when
    final var started = sut.startup(context);

    // then - the start goes on, so that the broker stays in the cluster
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(healthCheckService.isRefused()).isTrue();
  }

  @Test
  void shouldLogTheMissingCapabilitiesAndTheBehaviorVersionsWhenRefusing() throws IOException {
    // given
    writeView(UNSUPPORTED_VIEW);
    startTracker();

    // when
    assertThat(sut.startup(context)).succeedsWithin(TIME_OUT);

    // then
    assertThat(recorder.getAppendedEvents())
        .filteredOn(event -> event.getLevel() == Level.ERROR)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage().getFormattedMessage())
                    .contains("[3, 7]", "8.12.0", "8.11.2"));
  }

  @Test
  void shouldLogOnlyTheFirstMissingCapabilitiesOfAHugeView() throws IOException {
    // given - a damaged view that stands for the ordinals 0 to 99_999_999
    writeView(new ClusterBehavior(100_000_000, new long[0], VIEW_VERSION));
    startTracker();

    // when
    assertThat(sut.startup(context)).succeedsWithin(TIME_OUT);

    // then
    final var first20 =
        IntStream.range(3, 23).mapToObj(String::valueOf).collect(Collectors.joining(", "));
    assertThat(healthCheckService.isRefused()).isTrue();
    assertThat(recorder.getAppendedEvents())
        .filteredOn(event -> event.getLevel() == Level.ERROR)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage().getFormattedMessage())
                    .contains("[" + first20 + ", ...]"));
  }

  @Test
  void shouldLogAllMissingCapabilitiesWhenThereAreJustAsManyAsItLists() throws IOException {
    // given - a view that the binary misses 20 capabilities of, as many as the log lists
    writeView(ClusterBehavior.ofOrdinals(VIEW_VERSION, IntStream.range(3, 23).toArray()));
    startTracker();

    // when
    assertThat(sut.startup(context)).succeedsWithin(TIME_OUT);

    // then - they are all listed, without a sign that some are left out
    final var all =
        IntStream.range(3, 23).mapToObj(String::valueOf).collect(Collectors.joining(", "));
    assertThat(recorder.getAppendedEvents())
        .filteredOn(event -> event.getLevel() == Level.ERROR)
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage().getFormattedMessage()).contains("[" + all + "]"));
  }

  @Test
  void shouldCheckTheViewOnlyOnceTheTrackerHasStarted() throws IOException {
    // given - until its actor starts, the tracker has not read the view and returns the empty set
    writeView(UNSUPPORTED_VIEW);
    final var started = sut.startup(context);
    assertThat(started).isNotDone();

    // when
    startTracker();

    // then
    assertThat(started).succeedsWithin(TIME_OUT);
    assertThat(healthCheckService.isRefused()).isTrue();
  }

  private void writeView(final ClusterBehavior view) throws IOException {
    new LocalViewFile(dataDirectory).write(view);
  }

  private void startTracker() {
    assertThat(actorScheduler.get().submitActor(tracker)).succeedsWithin(TIME_OUT);
  }
}
