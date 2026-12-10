/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.metadata.store.log;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

final class MetaStoreHealthTest {

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  private final FakeCommittedLog log = new FakeCommittedLog();
  private final InstantSource clock = InstantSource.fixed(Instant.ofEpochMilli(1));

  @Test
  void shouldBeHealthyAndReadyWhileTheViewAppliesTheLog() {
    // given
    final var machine = start();

    // when
    final var health = new MetaStoreHealth(machine, () -> 0, clock);

    // then
    assertThat(health.getHealthReport().getStatus()).isEqualTo(HealthStatus.HEALTHY);
    assertThat(health.isReady()).isTrue();
  }

  @Test
  void shouldBeUnhealthyWhenTheLogCannotBeReplayedAtTheStart() {
    // given a log with an entry that no reader of this version can decode
    log.commit(log.append(new byte[] {(byte) 0xc1}));

    // when
    final var health = new MetaStoreHealth(start(), () -> 0, clock);

    // then the broker starts the store, which reports why it cannot serve
    assertThat(health.getHealthReport().getStatus()).isEqualTo(HealthStatus.UNHEALTHY);
    assertThat(health.isReady()).isFalse();
  }

  @Test
  void shouldTellItsListenersWhenTheViewStalls() {
    // given
    final var machine = start();
    final var health = new MetaStoreHealth(machine, () -> 0, clock);
    final List<HealthReport> failures = new ArrayList<>();
    health.addFailureListener(new RecordingListener(failures));

    // when
    log.commit(log.append(new byte[] {(byte) 0xc1}));
    scheduler.workUntilDone();

    // then
    assertThat(failures)
        .singleElement()
        .satisfies(report -> assertThat(report.getStatus()).isEqualTo(HealthStatus.UNHEALTHY));
  }

  @Test
  void shouldTellAListenerAddedAfterTheViewStalled() {
    // given a view that stalled before the monitor added its listener
    final var machine = start();
    final var health = new MetaStoreHealth(machine, () -> 0, clock);
    log.commit(log.append(new byte[] {(byte) 0xc1}));
    scheduler.workUntilDone();
    final List<HealthReport> failures = new ArrayList<>();

    // when
    health.addFailureListener(new RecordingListener(failures));

    // then
    assertThat(failures)
        .singleElement()
        .satisfies(report -> assertThat(report.getStatus()).isEqualTo(HealthStatus.UNHEALTHY));
  }

  @Test
  void shouldNotTellAListenerAddedWhileTheViewIsHealthy() {
    // given
    final var health = new MetaStoreHealth(start(), () -> 0, clock);
    final List<HealthReport> failures = new ArrayList<>();

    // when
    health.addFailureListener(new RecordingListener(failures));

    // then
    assertThat(failures).isEmpty();
  }

  @Test
  void shouldBeDeadOnceClosed() {
    // given
    final var machine = start();
    final var health = new MetaStoreHealth(machine, () -> 0, clock);

    // when
    machine.closeAsync();
    scheduler.workUntilDone();

    // then
    assertThat(health.getHealthReport().getStatus()).isEqualTo(HealthStatus.DEAD);
    assertThat(health.isReady()).isFalse();
  }

  @Test
  void shouldNotBeReadyAsALeaderUntilItAppliedTheInitialEntryOfItsTerm() {
    // given a replica that leads in term 2, whose initial entry is not committed yet
    final var machine = start();
    final var initial = log.appendRaftEntry(2);
    final var health = new MetaStoreHealth(machine, () -> 2, clock);
    assertThat(health.isReady()).isFalse();

    // when
    log.commit(initial);
    scheduler.workUntilDone();

    // then
    assertThat(health.isReady()).isTrue();
    assertThat(health.getHealthReport().getStatus()).isEqualTo(HealthStatus.HEALTHY);
  }

  private MetaStoreStateMachine start() {
    final var machine = new MetaStoreStateMachine(log);
    scheduler.submitActor(machine);
    scheduler.workUntilDone();
    return machine;
  }

  private record RecordingListener(List<HealthReport> failures) implements FailureListener {
    @Override
    public void onFailure(final HealthReport report) {
      failures.add(report);
    }

    @Override
    public void onRecovered(final HealthReport report) {}

    @Override
    public void onUnrecoverableFailure(final HealthReport report) {}
  }
}
