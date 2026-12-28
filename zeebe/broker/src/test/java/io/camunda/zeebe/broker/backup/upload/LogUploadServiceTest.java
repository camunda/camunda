/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.camunda.zeebe.backup.upload.LogUploadMetrics;
import io.camunda.zeebe.backup.upload.LogUploader;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.backup.upload.UploadGapException;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.clock.ControlledActorClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.InstantSource;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Exercises the actor's scheduling, coalescing, backoff, and shutdown behavior against a stubbed
 * {@link LogUploader}. Real uploads and failover are covered by {@code LogUploaderTest} and {@code
 * ContinuousLogUploadIT}.
 */
final class LogUploadServiceTest {

  private ActorScheduler scheduler;
  private LogUploadMetrics metrics;

  @BeforeEach
  void setUp() {
    scheduler = ActorScheduler.newActorScheduler().build();
    scheduler.start();
    metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
  }

  @AfterEach
  void tearDown() throws Exception {
    scheduler.stop().get(10, TimeUnit.SECONDS);
  }

  @Test
  void shouldRunOnDaemonPlatformThreadSurviveOutageAndRecover() {
    // given
    final var failing = new AtomicBoolean(true);
    final var workerThread = new AtomicReference<Thread>();
    final var closedResource = new AtomicBoolean(false);
    final var uploader =
        stubUploader(
            targetIndex -> {
              workerThread.set(Thread.currentThread());
              if (failing.get()) {
                throw new IllegalStateException("simulated outage");
              }
              return new UploadResult.UpToDate(targetIndex);
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofMillis(50),
            () -> 1L,
            Duration.ofMillis(200),
            Duration.ofSeconds(5),
            new Random(1L),
            () -> closedResource.set(true));

    // when - actor starts while store is unreachable
    scheduler.submitActor(service).join();
    try {
      // then - enters outage on a daemon platform upload thread (not the actor thread)
      await("enters outage on a daemon platform upload thread")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> {
                assertThat(metrics.isOutage()).isTrue();
                assertThat(workerThread.get().isVirtual()).isFalse();
                assertThat(workerThread.get().isDaemon()).isTrue();
                assertThat(workerThread.get().getName()).startsWith("zeebe-log-upload-p1-");
              });

      // when - store recovers
      failing.set(false);

      // then - periodic tick clears outage
      await("recovers from outage")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(metrics.isOutage()).isFalse());

      // when - on-demand catchup runs
      final var onDemand = service.uploadUpTo(2L).join(5, TimeUnit.SECONDS);

      // then
      assertThat(onDemand).isEqualTo(new UploadResult.UpToDate(2L));
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }

    assertThat(closedResource.get()).isTrue();
  }

  @Test
  void shouldLetReplacingServiceReportItsOwnMetricsOnTheSameRegistry() {
    // given - a service of a previous leadership reported an outage
    final var registry = new SimpleMeterRegistry();
    final var previousMetrics = new LogUploadMetrics(registry, InstantSource.system());
    previousMetrics.setOutage(true);
    final var previous =
        new LogUploadService(
            1,
            stubUploader(UploadResult.UpToDate::new),
            previousMetrics,
            Duration.ofHours(1),
            () -> 1L,
            interval -> interval,
            () -> {});
    scheduler.submitActor(previous).join();
    previous.closeAsync().join(5, TimeUnit.SECONDS);

    // when - the service of the next leadership registers its metrics on the same registry
    final var nextMetrics = new LogUploadMetrics(registry, InstantSource.system());
    nextMetrics.setOutage(false);
    nextMetrics.recordLag(42L, 42L);

    // then
    assertThat(registry.get("zeebe.backup.log.upload.outage").gauge().value()).isZero();
    assertThat(registry.get("zeebe.backup.log.upload.lag.bytes").gauge().value()).isEqualTo(42.0);
  }

  @Test
  void shouldInterruptWorkerAndCloseResourcesOnceBeforeDrainTimeout() throws Exception {
    // given
    final var started = new CountDownLatch(1);
    final var workerExited = new AtomicBoolean(false);
    final var workerWasInterrupted = new AtomicBoolean(false);
    final var closedAfterWorkerExit = new AtomicBoolean(false);
    final var closeCount = new AtomicInteger();
    final var uploader =
        stubUploader(
            targetIndex -> {
              started.countDown();
              try {
                new CountDownLatch(1).await();
                throw new AssertionError("Unreachable: latch is never released");
              } catch (final InterruptedException e) {
                workerWasInterrupted.set(true);
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while uploading", e);
              } finally {
                workerExited.set(true);
              }
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofHours(1),
            () -> 1L,
            Duration.ofHours(1),
            Duration.ofHours(1),
            new Random(1L),
            () -> {
              closeCount.incrementAndGet();
              closedAfterWorkerExit.set(workerExited.get());
            });
    scheduler.submitActor(service).join();

    // when - worker blocks and service closes; the hour-long drainTimeout never elapses
    final var future = service.uploadUpTo(1L);
    assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
    service.closeAsync().join(5, TimeUnit.SECONDS);

    // then - worker was interrupted and exited before onClose ran; pending/new calls fail
    assertThat(workerWasInterrupted.get()).isTrue();
    assertThat(workerExited.get()).isTrue();
    assertThat(closedAfterWorkerExit.get()).isTrue();
    assertThat(closeCount).hasValue(1);
    assertThatThrownBy(() -> future.join(5, TimeUnit.SECONDS)).isInstanceOf(Exception.class);
    assertThatThrownBy(() -> service.uploadUpTo(1L).join(2, TimeUnit.SECONDS))
        .isInstanceOf(Exception.class);
  }

  @Test
  void shouldCoalesceConcurrentOnDemandRequestsIntoOneFollowUpRun() throws Exception {
    // given
    final var targets = new CopyOnWriteArrayList<Long>();
    final var activeWorkers = new AtomicInteger();
    final var maxConcurrentWorkers = new AtomicInteger();
    final var gate = new CountDownLatch(1);
    final var enteredFirstUpload = new CountDownLatch(1);
    final var uploader =
        stubUploader(
            targetIndex -> {
              targets.add(targetIndex);
              maxConcurrentWorkers.accumulateAndGet(activeWorkers.incrementAndGet(), Math::max);
              enteredFirstUpload.countDown();
              try {
                awaitUninterruptibly(gate);
                return new UploadResult.UpToDate(targetIndex);
              } finally {
                activeWorkers.decrementAndGet();
              }
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofMillis(1),
            () -> 2L,
            Duration.ofSeconds(1),
            Duration.ofSeconds(5),
            new Random(1L),
            () -> {});

    // when - queue 3 concurrent on-demand requests while first run is blocked
    scheduler.submitActor(service).join();
    try {
      assertThat(enteredFirstUpload.await(5, TimeUnit.SECONDS)).isTrue();
      final var f1 = service.uploadUpTo(3L);
      final var f2 = service.uploadUpTo(4L);
      final var f3 = service.uploadUpTo(5L);

      // then - requests queue on the actor without starting another run
      await("on-demand requests queued on actor without starting another run")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                assertThat(service.pendingOnDemandCount().join(5, TimeUnit.SECONDS)).isEqualTo(3);
                assertThat(activeWorkers.get()).isEqualTo(1);
              });

      gate.countDown();

      // then - one follow-up run serves all three callers at the highest requested target
      final var coalesced = new UploadResult.UpToDate(5L);
      assertThat(f1.join(5, TimeUnit.SECONDS)).isEqualTo(coalesced);
      assertThat(f2.join(5, TimeUnit.SECONDS)).isEqualTo(coalesced);
      assertThat(f3.join(5, TimeUnit.SECONDS)).isEqualTo(coalesced);
      assertThat(targets).startsWith(2L, 5L);
      assertThat(maxConcurrentWorkers.get()).isEqualTo(1);
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldCoalesceFromEarliestReplayStartWithoutPeriodicUploads() throws Exception {
    // given
    final var uploader = mock(LogUploader.class);
    final var entered = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    when(uploader.uploadUpTo(10L, 5L))
        .thenAnswer(
            ignored -> {
              entered.countDown();
              release.await();
              return new UploadResult.UpToDate(10L);
            });
    when(uploader.uploadUpTo(30L, 12L)).thenReturn(new UploadResult.UpToDate(30L));
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            null,
            () -> 1L,
            interval -> {
              throw new AssertionError("unexpected timer");
            },
            () -> {});
    scheduler.submitActor(service).join();
    try {
      // when
      service.uploadUpTo(10L, 5L);
      assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
      final var newer = service.uploadUpTo(30L, 22L);
      final var older = service.uploadUpTo(20L, 12L);
      assertThat(service.pendingOnDemandCount().join()).isEqualTo(2);
      release.countDown();

      // then
      assertThat(newer.join(5, TimeUnit.SECONDS)).isEqualTo(new UploadResult.UpToDate(30L));
      assertThat(older.join(5, TimeUnit.SECONDS)).isEqualTo(new UploadResult.UpToDate(30L));
    } finally {
      release.countDown();
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldBoundPeriodicTicksToCommitIndex() {
    // given
    final var targets = new CopyOnWriteArrayList<Long>();
    final var uploader =
        stubUploader(
            targetIndex -> {
              targets.add(targetIndex);
              return new UploadResult.UpToDate(targetIndex);
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofMillis(20),
            () -> 2L,
            Duration.ofSeconds(1),
            Duration.ofSeconds(5),
            new Random(1L),
            () -> {});

    // when
    scheduler.submitActor(service).join();
    try {
      // then
      await("periodic ticks run")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(targets).hasSizeGreaterThanOrEqualTo(2));
      assertThat(List.copyOf(targets)).containsOnly(2L);
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldFinishClosingAfterDrainTimeoutButCloseResourcesOnlyOnceHungWorkerExits()
      throws Exception {
    // given
    final var enteredWorker = new CountDownLatch(1);
    final var allowWorkerExit = new CountDownLatch(1);
    final var workerExited = new AtomicBoolean(false);
    final var closedAfterExit = new AtomicBoolean(false);
    final var closeCount = new AtomicInteger();
    final var uploader =
        stubUploader(
            targetIndex -> {
              enteredWorker.countDown();
              // Simulates uninterruptible I/O until allowWorkerExit fires.
              awaitUninterruptibly(allowWorkerExit);
              workerExited.set(true);
              return new UploadResult.UpToDate(targetIndex);
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofHours(1),
            () -> 1L,
            Duration.ofHours(1),
            Duration.ofMillis(50),
            new Random(1L),
            () -> {
              closeCount.incrementAndGet();
              closedAfterExit.set(workerExited.get());
            });
    scheduler.submitActor(service).join();
    service.uploadUpTo(1L);
    assertThat(enteredWorker.await(5, TimeUnit.SECONDS)).isTrue();

    try {
      // when - close while the worker ignores the interrupt past drainTimeout
      service.closeAsync().join(5, TimeUnit.SECONDS);

      // then - closing finished without closing resources the stuck worker may still use
      assertThat(workerExited.get()).isFalse();
      assertThat(closeCount).hasValue(0);
    } finally {
      allowWorkerExit.countDown();
    }

    // then - resources close exactly once after the worker exits
    await("resources close once the worker exits")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(closeCount).hasValue(1));
    assertThat(closedAfterExit.get()).isTrue();
  }

  @Test
  void shouldTriggerImmediateFollowUpWhenPeriodicTickFiresDuringSlowUpload() throws Exception {
    // given - a pinned clock and no initial jitter; the first upload blocks until the next periodic
    // tick fired and coalesced
    final var clock = new ControlledActorClock();
    clock.pinCurrentTime();
    final var clockedScheduler = ActorScheduler.newActorScheduler().setActorClock(clock).build();
    clockedScheduler.start();
    final var interval = Duration.ofMinutes(1);
    final var commitIndex = new AtomicLong(1L);
    final var targets = new CopyOnWriteArrayList<Long>();
    final var firstUploadStarted = new CountDownLatch(1);
    final var releaseFirstUpload = new CountDownLatch(1);
    final var uploader =
        stubUploader(
            targetIndex -> {
              if (targets.isEmpty()) {
                firstUploadStarted.countDown();
                awaitUninterruptibly(releaseFirstUpload);
              }
              targets.add(targetIndex);
              return new UploadResult.UpToDate(targetIndex);
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            interval,
            commitIndex::get,
            Duration.ofSeconds(5),
            Duration.ofSeconds(5),
            new Random() {
              @Override
              public long nextLong(final long bound) {
                return 0L;
              }
            },
            () -> {});

    try {
      clockedScheduler.submitActor(service).join();
      assertThat(firstUploadStarted.await(5, TimeUnit.SECONDS)).isTrue();

      // when - the next periodic tick fires while the first upload is still running
      clock.addTime(interval);
      await("next periodic tick coalesces while first upload is active")
          .atMost(Duration.ofSeconds(5))
          .until(() -> service.isPeriodicPending().join(5, TimeUnit.SECONDS));
      commitIndex.set(2L);
      releaseFirstUpload.countDown();

      // then - the follow-up runs on completion without waiting for another interval
      await("coalesced periodic tick runs on completion")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(targets).containsExactly(1L, 2L));
    } finally {
      releaseFirstUpload.countDown();
      service.closeAsync().join(5, TimeUnit.SECONDS);
      clockedScheduler.stop().get(10, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldTrackFirstGapSeparatelyWhenStoreOutageTransitionsIntoUploadGap() {
    // given - store outage first, then a verified gap once the store is reachable again
    final var storeReachable = new AtomicBoolean(false);
    final var uploader =
        stubUploader(
            targetIndex -> {
              if (!storeReachable.get()) {
                throw new IllegalStateException("simulated outage");
              }
              throw new UploadGapException(2L, 5L, OptionalLong.of(1L));
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofMillis(25),
            () -> 5L,
            Duration.ofMillis(50),
            Duration.ofSeconds(5),
            new Random(1L),
            () -> {});

    // when - enters ordinary outage first, then store recovers exposing the gap
    scheduler.submitActor(service).join();
    try {
      await("enters ordinary store outage first")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                assertThat(metrics.isOutage()).isTrue();
                assertThat(service.isGapLogged().join(5, TimeUnit.SECONDS)).isFalse();
              });

      storeReachable.set(true);

      // then - gapLogged flips true even though outage was already active
      await("logs gap separately even though outage had already started")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () -> {
                assertThat(metrics.isOutage()).isTrue();
                assertThat(service.isGapLogged().join(5, TimeUnit.SECONDS)).isTrue();
              });
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldStopPeriodicUploadsWithoutOutageWhenStoreExposesNoObjectStore() {
    // given
    final var uploads = new AtomicInteger();
    final var unsupported =
        new ObjectStoreUnsupportedException(1, new UnsupportedOperationException("no store"));
    final var uploader =
        stubUploader(
            targetIndex -> {
              uploads.incrementAndGet();
              throw unsupported;
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofMillis(25),
            () -> 5L,
            Duration.ofMillis(50),
            Duration.ofSeconds(5),
            new Random(1L),
            () -> {});

    // when
    scheduler.submitActor(service).join();
    try {
      await("stops periodic uploads")
          .atMost(Duration.ofSeconds(5))
          .until(() -> service.isPeriodicUploadsStopped().join(5, TimeUnit.SECONDS));

      // then - no further periodic uploads, no outage, and on-demand requests still fail
      await("schedules no further periodic upload")
          .during(Duration.ofMillis(300))
          .atMost(Duration.ofSeconds(2))
          .until(() -> uploads.get() == 1);
      assertThat(metrics.isOutage()).isFalse();
      assertThat(service.uploadUpTo(5L))
          .failsWithin(Duration.ofSeconds(5))
          .withThrowableThat()
          .withCause(unsupported);
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
    }
  }

  @Test
  void shouldNotRefirePeriodicTickInTightLoopForSubMillisecondInterval() throws Exception {
    // given - a pinned clock, so a tick timer only fires once a full millisecond was added
    final var clock = new ControlledActorClock();
    clock.pinCurrentTime();
    final var clockedScheduler = ActorScheduler.newActorScheduler().setActorClock(clock).build();
    clockedScheduler.start();
    final var targets = new CopyOnWriteArrayList<Long>();
    final var uploader =
        stubUploader(
            targetIndex -> {
              targets.add(targetIndex);
              return new UploadResult.UpToDate(targetIndex);
            });
    final var service =
        new LogUploadService(
            1,
            uploader,
            metrics,
            Duration.ofNanos(500_000),
            () -> 1L,
            interval -> Duration.ZERO,
            () -> {});

    try {
      // when - the first tick fires immediately and schedules the next tick
      clockedScheduler.submitActor(service).join();

      // then - no further upload runs while the clock stands still
      await("first periodic upload")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(targets).hasSize(1));
      await("no timer re-fires without clock advance")
          .during(Duration.ofMillis(300))
          .atMost(Duration.ofSeconds(2))
          .untilAsserted(() -> assertThat(targets).hasSize(1));

      // when - one millisecond passes
      clock.addTime(Duration.ofMillis(1));

      // then - the next tick fires
      await("next periodic upload after one millisecond")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(targets).hasSizeGreaterThanOrEqualTo(2));
    } finally {
      service.closeAsync().join(5, TimeUnit.SECONDS);
      clockedScheduler.stop().get(10, TimeUnit.SECONDS);
    }
  }

  private static LogUploader stubUploader(final UploadStub stub) {
    // stubOnly: periodic ticks would otherwise accumulate recorded invocations on the mock.
    final var uploader = mock(LogUploader.class, withSettings().stubOnly());
    when(uploader.uploadUpTo(anyLong(), anyLong()))
        .thenAnswer(invocation -> stub.upload(invocation.getArgument(0, Long.class)));
    return uploader;
  }

  private static void awaitUninterruptibly(final CountDownLatch latch) {
    boolean interrupted = false;
    try {
      while (true) {
        try {
          latch.await();
          return;
        } catch (final InterruptedException e) {
          interrupted = true;
        }
      }
    } finally {
      if (interrupted) {
        Thread.currentThread().interrupt();
      }
    }
  }

  @FunctionalInterface
  private interface UploadStub {
    UploadResult upload(long targetIndex);
  }
}
