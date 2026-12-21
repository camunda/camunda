/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.client.impl.worker;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobWorkerMetrics;
import io.camunda.client.api.worker.metrics.MicrometerJobWorkerMetricsBuilder.Names;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MockClock;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleConfig;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

final class JobWorkerPollMetricsTest {

  private static final Duration POLL_INTERVAL = Duration.ofSeconds(30);

  private final DeterministicScheduler executor = new DeterministicScheduler();
  private final CapturingJobPoller poller = new CapturingJobPoller();

  @Test
  void shouldReportAPollAsStartedWhileItHasNoResponse() {
    // given
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      // when the worker sends its first poll and gets no answer
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // then the poll counts as in flight, instead of the worker looking merely idle
      assertThat(metrics.pollsStarted).hasValue(1);
      assertThat(metrics.pollsCompleted).hasValue(0);
    }
  }

  @Test
  void shouldReportAPollAsCompletedWhenItSucceeds() {
    // given
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // when the poll gets an empty response
      poller.done.accept(0);

      // then
      assertThat(metrics.pollsCompleted).hasValue(1);
    }
  }

  @Test
  void shouldReportAPollAsCompletedBeforeTheJobsOfItsResponseRun() {
    // given a poller that, like the real one, reports the response before it hands out the jobs,
    // and only then calls the done callback
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final AtomicInteger pollsCompletedWhenJobsWouldRun = new AtomicInteger(-1);
    final JobPoller inlinePoller =
        new JobPoller() {
          @Override
          public void poll(
              final int maxJobsToActivate,
              final Consumer<ActivatedJob> jobConsumer,
              final IntConsumer doneCallback,
              final Consumer<Throwable> errorCallback,
              final BooleanSupplier openSupplier) {
            throw new UnsupportedOperationException("the worker must use the response callback");
          }

          @Override
          public void poll(
              final int maxJobsToActivate,
              final Consumer<ActivatedJob> jobConsumer,
              final Runnable responseCallback,
              final IntConsumer doneCallback,
              final Consumer<Throwable> errorCallback,
              final BooleanSupplier openSupplier) {
            responseCallback.run();
            // the point where the jobs would be dispatched, possibly inline on this thread
            pollsCompletedWhenJobsWouldRun.set(metrics.pollsCompleted.get());
            doneCallback.accept(1);
          }
        };

    try (final JobWorkerImpl ignored = createWorker(metrics, inlinePoller)) {
      // when the poll gets its response, and the jobs would run before the done callback
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // then the poll no longer counts as in flight while the jobs run, and is ended only once
      assertThat(pollsCompletedWhenJobsWouldRun).hasValue(1);
      assertThat(metrics.pollsCompleted).hasValue(1);
    }
  }

  @Test
  void shouldReportAPollAsCompletedWhenItFails() {
    // given
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // when the poll fails
      poller.error.accept(new IllegalStateException("The gateway is gone"));

      // then a failed poll is not mistaken for a stalled one
      assertThat(metrics.pollsCompleted).hasValue(1);
    }
  }

  @Test
  void shouldReportThePollInFlightAsCompletedWhenTheWorkerCloses() {
    // given a worker with a poll that never gets an answer
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final JobWorkerImpl worker = createWorker(metrics);
    executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

    // when the worker is closed, after which the poll never reports back
    worker.close();

    // then the closed worker is not reported as stalled
    assertThat(metrics.pollsCompleted).hasValue(1);
  }

  @Test
  void shouldNotLeavePollInFlightWhenTheWorkerClosesWhileThePollStarts() {
    // given metrics that close the worker before the start of a poll is recorded, which is what
    // a close on another thread looks like when it lands between the worker's check and its report
    final MockClock clock = new MockClock();
    final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    final Tags tags = Tags.of("type", "payment");
    final JobWorkerMetrics micrometer =
        JobWorkerMetrics.micrometer().withMeterRegistry(meterRegistry).withTags(tags).build();
    final LongTaskTimer pollInFlight =
        meterRegistry.more().longTaskTimer(Names.POLL_IN_FLIGHT.asString(), tags);
    final AtomicReference<JobWorkerImpl> worker = new AtomicReference<>();
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public Runnable pollStarted() {
            worker.get().close();
            return micrometer.pollStarted();
          }
        };

    try (final JobWorkerImpl created = createWorker(metrics)) {
      worker.set(created);

      // when the worker sends its first poll
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      clock.add(Duration.ofMinutes(10));

      // then the closed worker is not reported as stalled
      assertThat(pollInFlight.activeTasks()).isZero();
    }
  }

  @Test
  void shouldKeepPollingWhenTheMetricsThrow() {
    // given metrics that fail on every poll report
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public Runnable pollStarted() {
            throw new IllegalStateException("The metrics are broken");
          }
        };

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      assertThat(poller.polls).hasValue(1);

      // when the poll gets its answer
      poller.done.accept(0);

      // then the worker still releases its poller and polls again
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      assertThat(poller.polls).hasValue(2);
    }
  }

  @Test
  void shouldKeepPollingWhenEndingAPollInTheMetricsThrows() {
    // given metrics whose callback to end a poll fails
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public Runnable pollStarted() {
            return () -> {
              throw new IllegalStateException("The metrics are broken");
            };
          }
        };

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      assertThat(poller.polls).hasValue(1);

      // when the poll gets its answer
      poller.done.accept(0);

      // then the worker still releases its poller and polls again
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      assertThat(poller.polls).hasValue(2);
    }
  }

  @Test
  void shouldTrackThePollsOfWorkersSharingOneMetricsInstanceApart() {
    // given two workers that were built with the very same metrics instance
    final MockClock clock = new MockClock();
    final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    final Tags tags = Tags.of("type", "payment");
    final JobWorkerMetrics shared =
        JobWorkerMetrics.micrometer().withMeterRegistry(meterRegistry).withTags(tags).build();
    final LongTaskTimer pollInFlight =
        meterRegistry.more().longTaskTimer(Names.POLL_IN_FLIGHT.asString(), tags);
    final CapturingJobPoller otherPoller = new CapturingJobPoller();

    try (final JobWorkerImpl ignored = createWorker(shared, poller);
        final JobWorkerImpl alsoIgnored = createWorker(shared, otherPoller)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      clock.add(Duration.ofMinutes(10));
      assertThat(pollInFlight.activeTasks()).isEqualTo(2);

      // when one of them gets its answer
      poller.done.accept(0);

      // then the poll of the other one is still in flight and keeps ageing, instead of having been
      // ended along with it
      assertThat(pollInFlight.activeTasks()).isEqualTo(1);
      assertThat(pollInFlight.max(TimeUnit.MINUTES)).isGreaterThanOrEqualTo(10);

      // and it ends only through its own worker
      otherPoller.done.accept(0);
      assertThat(pollInFlight.activeTasks()).isZero();
    }
  }

  @Test
  void shouldKeepAgeingAPollWithoutResponseThroughMicrometer() {
    // given a worker on Micrometer metrics whose first poll is never answered
    final MockClock clock = new MockClock();
    final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry(SimpleConfig.DEFAULT, clock);
    final Tags tags = Tags.of("type", "payment");
    final JobWorkerMetrics metrics =
        JobWorkerMetrics.micrometer().withMeterRegistry(meterRegistry).withTags(tags).build();
    final LongTaskTimer pollInFlight =
        meterRegistry.more().longTaskTimer(Names.POLL_IN_FLIGHT.asString(), tags);

    try (final JobWorkerImpl ignored = createWorker(metrics)) {
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // when time passes without an answer
      clock.add(Duration.ofMinutes(10));

      // then the age of the poll in flight grows, which is the signal to alert on
      assertThat(pollInFlight.activeTasks()).isEqualTo(1);
      assertThat(pollInFlight.max(TimeUnit.MINUTES)).isGreaterThanOrEqualTo(10);

      // and it goes back to zero once the poll is answered
      poller.done.accept(0);
      assertThat(pollInFlight.activeTasks()).isZero();
    }
  }

  @Test
  void shouldNotReportAPollWhenTheWorkerHasNoFreeCapacity() {
    // given a worker whose executor has no free slot, as when long-running jobs fill it
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final JobExecutor fullExecutor = executorWithFreeCapacity(() -> 0);

    try (final JobWorkerImpl ignored = createWorker(metrics, poller, fullExecutor)) {
      // when the scheduler runs
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // then no request went out, and nothing is reported as in flight, which would make the busy
      // worker look stalled
      assertThat(poller.polls).hasValue(0);
      assertThat(metrics.pollsStarted).hasValue(0);
    }
  }

  @Test
  void shouldNotReportAPollWhenTheCapacityIsGoneByTheTimeItIsSent() {
    // given a worker whose executor has room when the poll is scheduled, and none a moment later,
    // when the poll itself checks again
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final AtomicInteger checks = new AtomicInteger();
    final JobExecutor racingExecutor =
        executorWithFreeCapacity(() -> checks.incrementAndGet() == 2 ? 0 : 5);

    try (final JobWorkerImpl ignored = createWorker(metrics, poller, racingExecutor)) {
      // when the poll finds the executor full and returns without sending a request
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

      // then it is not reported as started
      assertThat(poller.polls).hasValue(0);
      assertThat(metrics.pollsStarted).hasValue(0);

      // and the next poll, with room again, is reported and sent
      executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
      assertThat(poller.polls).hasValue(1);
      assertThat(metrics.pollsStarted).hasValue(1);
    }
  }

  @Test
  void shouldNotReportAPollWhenTheWorkerIsClosedByTheTimeItIsSent() {
    // given a worker that is closed after its poll was scheduled and before the poll checks again
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final AtomicInteger checks = new AtomicInteger();
    final AtomicReference<JobWorkerImpl> worker = new AtomicReference<>();
    final JobExecutor closingExecutor =
        executorWithFreeCapacity(
            () -> {
              if (checks.incrementAndGet() == 2) {
                worker.get().close();
              }
              return 5;
            });
    final JobWorkerImpl created = createWorker(metrics, poller, closingExecutor);
    worker.set(created);

    // when the poll finds the worker closed and returns without sending a request
    executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);

    // then it is not reported as started
    assertThat(poller.polls).hasValue(0);
    assertThat(metrics.pollsStarted).hasValue(0);
  }

  @Test
  void shouldEndAPollOnceWhenItsResponseComesBeforeTheWorkerCloses() {
    // given a worker whose poll has got its response
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final JobWorkerImpl worker = createWorker(metrics);
    executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
    poller.done.accept(0);
    assertThat(metrics.pollsCompleted).hasValue(1);

    // when the worker is closed afterwards
    worker.close();

    // then the poll that already ended is not ended a second time
    assertThat(metrics.pollsStarted).hasValue(1);
    assertThat(metrics.pollsCompleted).hasValue(1);
  }

  @Test
  void shouldEndAPollOnceWhenItsResponseComesAfterTheWorkerClosed() {
    // given a worker that is closed while its poll has no response
    final CountingJobWorkerMetrics metrics = new CountingJobWorkerMetrics();
    final JobWorkerImpl worker = createWorker(metrics);
    executor.tick(POLL_INTERVAL.getSeconds(), TimeUnit.SECONDS);
    worker.close();
    assertThat(metrics.pollsCompleted).hasValue(1);

    // when the response of that poll arrives late
    poller.done.accept(0);

    // then the poll is not ended a second time
    assertThat(metrics.pollsStarted).hasValue(1);
    assertThat(metrics.pollsCompleted).hasValue(1);
  }

  private JobWorkerImpl createWorker(final JobWorkerMetrics metrics) {
    return createWorker(metrics, poller);
  }

  private JobWorkerImpl createWorker(final JobWorkerMetrics metrics, final JobPoller jobPoller) {
    return createWorker(metrics, jobPoller, executor::execute);
  }

  private JobExecutor executorWithFreeCapacity(final IntSupplier freeCapacity) {
    return new JobExecutor() {
      @Override
      public void execute(final Runnable command) {
        executor.execute(command);
      }

      @Override
      public int freeCapacity() {
        return freeCapacity.getAsInt();
      }
    };
  }

  private JobWorkerImpl createWorker(
      final JobWorkerMetrics metrics, final JobPoller jobPoller, final JobExecutor jobExecutor) {
    return new JobWorkerImpl(
        32,
        executor,
        POLL_INTERVAL,
        Mockito.mock(JobClient.class),
        (job, doneCallback) -> doneCallback,
        jobPoller,
        JobStreamer.noop(),
        delay -> delay,
        delay -> delay,
        metrics,
        jobExecutor,
        () -> 0L,
        Duration.ofSeconds(30));
  }

  private static final class CountingJobWorkerMetrics implements JobWorkerMetrics {
    private final AtomicInteger pollsStarted = new AtomicInteger();
    private final AtomicInteger pollsCompleted = new AtomicInteger();

    @Override
    public Runnable pollStarted() {
      pollsStarted.incrementAndGet();
      return pollsCompleted::incrementAndGet;
    }
  }

  /** A poller that never answers by itself, so a test decides how and when a poll ends. */
  private static final class CapturingJobPoller implements JobPoller {
    private final AtomicInteger polls = new AtomicInteger();
    private volatile IntConsumer done;
    private volatile Consumer<Throwable> error;

    @Override
    public void poll(
        final int maxJobsToActivate,
        final Consumer<ActivatedJob> jobConsumer,
        final IntConsumer doneCallback,
        final Consumer<Throwable> errorCallback,
        final BooleanSupplier openSupplier) {
      polls.incrementAndGet();
      done = doneCallback;
      error = errorCallback;
    }
  }
}
