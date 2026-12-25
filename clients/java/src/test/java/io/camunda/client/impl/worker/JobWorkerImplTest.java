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

import static io.camunda.client.impl.CamundaClientEnvironmentVariables.CAMUNDA_CLIENT_WORKER_STREAM_ENABLED;
import static io.camunda.client.impl.worker.SneakyThrow.sneakyThrow;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.SoftAssertions.assertSoftly;

import com.google.common.util.concurrent.Uninterruptibles;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.api.worker.JobClient;
import io.camunda.client.api.worker.JobHandler;
import io.camunda.client.api.worker.JobWorker;
import io.camunda.client.api.worker.JobWorkerBuilderStep1.JobWorkerBuilderStep3;
import io.camunda.client.api.worker.JobWorkerMetrics;
import io.camunda.client.impl.CamundaClientBuilderImpl;
import io.camunda.client.impl.CamundaClientImpl;
import io.camunda.client.impl.CamundaObjectMapper;
import io.camunda.client.impl.response.ActivatedJobImpl;
import io.camunda.client.impl.util.Environment;
import io.camunda.client.impl.util.EnvironmentExtension;
import io.camunda.client.impl.util.JobWorkerExecutors;
import io.camunda.zeebe.gateway.protocol.GatewayGrpc;
import io.camunda.zeebe.gateway.protocol.GatewayGrpc.GatewayImplBase;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivateJobsResponse;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.ActivatedJob;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.FailJobRequest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.FailJobResponse;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass.StreamActivatedJobsRequest;
import io.grpc.ManagedChannel;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import io.grpc.testing.GrpcCleanupRule;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.hamcrest.Matchers;
import org.jmock.lib.concurrent.DeterministicScheduler;
import org.junit.Rule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.migrationsupport.rules.ExternalResourceSupport;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.Mockito;

@SuppressWarnings("resource")
@ExtendWith({ExternalResourceSupport.class, EnvironmentExtension.class})
final class JobWorkerImplTest {

  private static final JobHandler NOOP_JOB_HANDLER = (client, job) -> {};
  private static final long SLOW_POLL_DELAY_IN_MS = 1_000L;
  // keeps the keys of pushed jobs apart from those of the polled ones
  private static final long STREAMED_JOB_KEY_OFFSET = 100L;
  private static final long STARVING_PUSH_JOB_KEY_OFFSET = 900L;
  private static final Duration SLOW_POLL_THRESHOLD = Duration.ofMillis(SLOW_POLL_DELAY_IN_MS / 2);
  private static final int MAX_JOBS_ACTIVE = 4;
  private static final long POLL_INTERVAL_IN_MS = 50L;
  private static final Duration JOB_TIMEOUT = Duration.ofMinutes(5);
  // How long a push waits for a slot before it is refused, short so a refused push does not hold up
  // a test that runs it on its own thread.
  private static final Duration PUSH_WAIT = Duration.ofMillis(50);
  // A clock frozen in time: a job measured against a positive timeout is always still within it.
  private static final LongSupplier WITHIN_ACTIVATION = () -> 0L;

  @Rule public final GrpcCleanupRule grpcCleanup = new GrpcCleanupRule();

  private MockedGateway gateway;
  private CamundaClient client;
  private ManagedChannel channel;

  // Keep this explicit teardown so the client closes before the migrated JUnit 4 GrpcCleanupRule
  // checks that its channel has been released; @AutoClose runs too late for this mixed test.
  @AfterEach
  void tearDown() {
    if (client != null) {
      client.close();
    }
  }

  @BeforeEach
  void setup() throws IOException {
    gateway = new MockedGateway();

    // ensure all gRPC resources are registered for cleanup. Since clients identify the in-process
    // server by its name, these names should be unique. gRPC advocates this in its test examples:
    // see https://github.com/grpc/grpc-java/tree/v1.35.0/examples/src/test/java/io/grpc/examples
    final String serverName = InProcessServerBuilder.generateName();
    grpcCleanup.register(
        InProcessServerBuilder.forName(serverName)
            .directExecutor()
            .addService(gateway)
            .build()
            .start());
    channel =
        grpcCleanup.register(InProcessChannelBuilder.forName(serverName).directExecutor().build());

    client =
        new CamundaClientImpl(
            new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
            channel,
            GatewayGrpc.newStub(channel));
  }

  @Test
  void shouldBackoffWhenGatewayRespondsWithResourceExhausted() {
    // given a gateway that responds with some jobs
    gateway.respondWith(TestData.jobs(10));

    // and a client with retry delay supplier that is slowing down polling
    client
        .newWorker()
        .jobType("test")
        .handler(NOOP_JOB_HANDLER)
        .backoffSupplier(prev -> SLOW_POLL_DELAY_IN_MS)
        .open();

    // and assuming that the gateway responded multiple times successfully with jobs
    gateway.startMeasuring();
    Awaitility.await()
        .pollInterval(Duration.ofMillis(10))
        .atMost(Duration.ofSeconds(1))
        .until(() -> gateway.getCountedPolls() > 3);
    gateway.stopMeasuring();

    // then polling is fast
    assertThat(gateway.getTimeBetweenLatestPolls()).isLessThan(SLOW_POLL_THRESHOLD);

    // when the gateway responds with errors
    gateway.respondWith(new StatusRuntimeException(Status.RESOURCE_EXHAUSTED));

    // then polling is slowed down
    gateway.startMeasuring();
    Awaitility.await()
        .pollInterval(Duration.ofMillis(100))
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(gateway.getTimeBetweenLatestPolls()).isGreaterThan(SLOW_POLL_THRESHOLD));
  }

  @Test
  void shouldBackoffWhenStreamEnabledOnPollSuccessAndResponseIsEmpty() {
    // given a gateway that responds with some jobs
    gateway.respondWith(TestData.jobs(0));

    // and a client with stream enabled and a stream no jobs backoff supplier that is slowing down
    // polling
    client
        .newWorker()
        .jobType("test")
        .handler(NOOP_JOB_HANDLER)
        .streamNoJobsBackoffSupplier(prev -> SLOW_POLL_DELAY_IN_MS)
        .streamEnabled(true)
        .open();

    // and assuming that the gateway responded multiple times successfully
    gateway.startMeasuring();
    Awaitility.await()
        .pollInterval(Duration.ofMillis(10))
        .atMost(Duration.ofSeconds(5))
        .until(() -> gateway.getCountedPolls() > 3);
    gateway.stopMeasuring();

    // since stream is enabled then we expect the poll to backoff
    assertThat(gateway.getTimeBetweenLatestPolls()).isGreaterThan(SLOW_POLL_THRESHOLD);
  }

  @Test
  void shouldOpenStreamIfOptedIn() {
    // given
    final JobWorkerBuilderStep3 builder =
        client.newWorker().jobType("test").handler(NOOP_JOB_HANDLER).streamEnabled(true);

    // when
    try (final JobWorker ignored = builder.open()) {
      // then
      Awaitility.await("until a stream is open")
          .pollInterval(Duration.ofMillis(100))
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(gateway.openStreams).hasSize(1));
    }
  }

  @Test
  void workerBuilderShouldOverrideEnvVariables() {
    // given
    Environment.system().put(CAMUNDA_CLIENT_WORKER_STREAM_ENABLED, "false");

    final CamundaClientBuilderImpl builder = new CamundaClientBuilderImpl();
    try (final CamundaClient configurationClient =
            builder.applyEnvironmentVariableOverrides(true).build();
        final CamundaClient camundaClient =
            new CamundaClientImpl(builder, channel, GatewayGrpc.newStub(channel))) {
      final JobWorkerBuilderStep3 jobWorkerBuilderStep3 =
          camundaClient.newWorker().jobType("test").handler(NOOP_JOB_HANDLER).streamEnabled(true);

      // when
      try (final JobWorker ignored = jobWorkerBuilderStep3.open()) {
        // then
        Awaitility.await("until a stream is open")
            .pollInterval(Duration.ofMillis(100))
            .atMost(Duration.ofSeconds(5))
            .untilAsserted(() -> assertThat(gateway.openStreams).hasSize(1));
      }
    }
  }

  @Test
  void shouldHandleOnlyCapacity() {
    // given
    final ScheduledExecutorService executor = Executors.newScheduledThreadPool(2);
    final ArrayList<io.camunda.client.api.response.ActivatedJob> jobs = new ArrayList<>();
    final CountDownLatch latch = new CountDownLatch(1);

    try (final CamundaClient client =
        new CamundaClientImpl(
            new CamundaClientBuilderImpl(),
            channel,
            GatewayGrpc.newStub(channel),
            new JobWorkerExecutors(executor, true))) {
      try (final JobWorker jobWorker =
          client
              .newWorker()
              .jobType("t")
              .handler(
                  (c, j) -> {
                    jobs.add(j);
                    Uninterruptibles.awaitUninterruptibly(latch);
                  })
              .pollInterval(Duration.ofHours(1))
              .maxJobsActive(1)
              .timeout(Duration.ofSeconds(5))
              .streamEnabled(true)
              .open()) {

        Awaitility.await("We need to wait until the streams have been opened")
            .until(() -> !gateway.openStreams.isEmpty());

        // when
        new Thread(() -> gateway.pushJobs(TestData.jobs(2))).start();
        Awaitility.await("Handler blocks after one").until(() -> jobs, Matchers.hasSize(1));
        latch.countDown();

        // then
        Awaitility.await("Handler should see both").until(() -> jobs, Matchers.hasSize(2));
      }
    }
  }

  @Test
  void shouldKeepPollingAfterHandlerExecutorRejectsJobs() {
    // given a worker whose handler executor can run a single job and rejects the rest, so that
    // most of an activated batch never reaches a handler
    final int maxJobsActive = 4;
    final AtomicInteger rejectedJobs = new AtomicInteger();
    final AtomicInteger handledJobs = new AtomicInteger();
    final CountDownLatch releaseHandler = new CountDownLatch(1);
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            (rejected, executor) -> {
              rejectedJobs.incrementAndGet();
              throw new RejectedExecutionException("Job handling executor is saturated");
            });
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(
                    (c, job) -> {
                      if (handledJobs.incrementAndGet() == 1) {
                        Uninterruptibles.awaitUninterruptibly(releaseHandler);
                      }
                    })
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .open()) {

      try {
        // when the executor rejects the rest of the activated batch
        Awaitility.await("Executor should reject the jobs it cannot run")
            .untilAtomic(rejectedJobs, Matchers.greaterThanOrEqualTo(maxJobsActive - 1));
      } finally {
        // and the handler capacity is free again, also when the check above failed: a handler left
        // waiting keeps its thread alive and holds up closing the client for 15 seconds
        releaseHandler.countDown();
      }

      // then the worker keeps activating jobs
      Awaitility.await("Worker should activate jobs again once capacity is free")
          .atMost(Duration.ofSeconds(10))
          .untilAtomic(handledJobs, Matchers.greaterThan(maxJobsActive));
    }
  }

  @Test
  void shouldKeepPollingWhileALongRunningJobHoldsPartOfTheCapacity() {
    // given a worker whose handler executor can run a single job and rejects the rest
    final int maxJobsActive = 4;
    final AtomicInteger rejectedJobs = new AtomicInteger();
    final CountDownLatch releaseHandler = new CountDownLatch(1);
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor =
        new ThreadPoolExecutor(
            1,
            1,
            0,
            TimeUnit.MILLISECONDS,
            new SynchronousQueue<>(),
            (rejected, executor) -> {
              rejectedJobs.incrementAndGet();
              throw new RejectedExecutionException("Job handling executor is saturated");
            });
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler((c, job) -> Uninterruptibles.awaitUninterruptibly(releaseHandler))
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .open()) {
      try {
        // when one job occupies the handler and the rest of the batch is rejected
        Awaitility.await("Executor should reject the jobs it cannot run")
            .untilAtomic(rejectedJobs, Matchers.greaterThanOrEqualTo(maxJobsActive - 1));

        // then the worker keeps asking for jobs to fill the capacity the rejected jobs gave back,
        // rather than waiting for the one running job to finish
        gateway.startMeasuring();
        Awaitility.await("Worker should keep activating jobs while one job is still running")
            .atMost(Duration.ofSeconds(10))
            .until(() -> gateway.getCountedPolls() > 1);
      } finally {
        releaseHandler.countDown();
      }
    }
  }

  @Test
  void shouldNotAskForMoreJobsThanItCanRunWhenAJobRunsAndIsRefusedAtTheSameTime() {
    // given a worker whose handler executor runs a job and then reports it as refused
    final int maxJobsActive = 3;
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor =
        DecliningExecutor.runningThenDeclining(Decline.REFUSES);
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(NOOP_JOB_HANDLER)
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .open()) {

      // when the worker has been through several rounds of activating those jobs
      Awaitility.await("Worker should activate jobs repeatedly")
          .atMost(Duration.ofSeconds(10))
          .until(() -> gateway.getRequestedJobCounts().size() >= 3);

      // then it never asks for more jobs than it is allowed to run at a time, which it would do if
      // it counted a job that both ran and was refused as two free slots instead of one
      assertThat(gateway.getRequestedJobCounts())
          .allSatisfy(requested -> assertThat(requested).isLessThanOrEqualTo(maxJobsActive));
    }
  }

  @Test
  void shouldAskOnlyForTheCapacityThatPushedJobsLeave() {
    // given a worker whose capacity is partly taken by jobs the broker pushed to it
    final int maxJobsActive = 4;
    final int pushedJobs = 3;
    final AtomicInteger runningJobs = new AtomicInteger();
    final CountDownLatch releaseHandlers = new CountDownLatch(1);
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = Executors.newFixedThreadPool(maxJobsActive);

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(
                    (c, job) -> {
                      runningJobs.incrementAndGet();
                      Uninterruptibles.awaitUninterruptibly(releaseHandlers);
                    })
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .streamEnabled(true)
                .open()) {

      try {
        Awaitility.await("Stream should be open").until(() -> !gateway.openStreams.isEmpty());
        pushJobsInBackground(pushedJobs);
        Awaitility.await("Pushed jobs should occupy the worker")
            .untilAtomic(runningJobs, Matchers.is(pushedJobs));

        // when the worker polls again
        // then it asks only for the jobs it can still run. Its own count of activated jobs says
        // every slot is free, since the jobs holding them were pushed and never counted.
        Awaitility.await("Worker should ask for its free capacity only")
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () -> assertThat(lastRequestedJobCount()).isEqualTo(maxJobsActive - pushedJobs));
      } finally {
        // also when the check above failed: a handler left waiting keeps its thread alive and
        // holds up closing the client for 15 seconds
        releaseHandlers.countDown();
      }
    }
  }

  @Test
  void shouldNotAskForJobsWhileItCannotRunAnyMore() {
    // given a worker whose capacity is taken in full by jobs the broker pushed to it
    final int maxJobsActive = 2;
    final AtomicInteger runningJobs = new AtomicInteger();
    final CountDownLatch releaseHandlers = new CountDownLatch(1);
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = Executors.newFixedThreadPool(maxJobsActive);

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(
                    (c, job) -> {
                      runningJobs.incrementAndGet();
                      Uninterruptibles.awaitUninterruptibly(releaseHandlers);
                    })
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .streamEnabled(true)
                .open()) {

      try {
        Awaitility.await("Stream should be open").until(() -> !gateway.openStreams.isEmpty());
        pushJobsInBackground(maxJobsActive);
        Awaitility.await("Pushed jobs should occupy the worker")
            .untilAtomic(runningJobs, Matchers.is(maxJobsActive));
        final int pollsBeforeItIsFull = gateway.getRequestedJobCounts().size();

        // when several poll intervals pass
        // then no request goes out, since every job it activated would go straight back
        Awaitility.await("Worker should stop asking for jobs it cannot run")
            .pollDelay(Duration.ofMillis(500))
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(gateway.getRequestedJobCounts())
                        .hasSizeLessThanOrEqualTo(pollsBeforeItIsFull + 1));
      } finally {
        releaseHandlers.countDown();
      }
    }
  }

  @Test
  void shouldHandBackAPolledJobWithoutWaitingForCapacity() {
    // given a worker that waits up to a job timeout for capacity, with most of its capacity taken
    // by jobs the broker pushed to it
    final int maxJobsActive = 4;
    final int pushedJobs = 3;
    final Duration jobTimeout = Duration.ofSeconds(30);
    final AtomicInteger runningJobs = new AtomicInteger();
    final CountDownLatch releaseHandlers = new CountDownLatch(1);
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = Executors.newFixedThreadPool(maxJobsActive);

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(
                    (c, job) -> {
                      runningJobs.incrementAndGet();
                      Uninterruptibles.awaitUninterruptibly(releaseHandlers);
                    })
                .maxJobsActive(maxJobsActive)
                .timeout(jobTimeout)
                .pollInterval(Duration.ofMillis(50))
                .streamEnabled(true)
                .open()) {

      try {
        Awaitility.await("Stream should be open").until(() -> !gateway.openStreams.isEmpty());
        pushJobsInBackground(pushedJobs);
        Awaitility.await("Pushed jobs should occupy the worker")
            .untilAtomic(runningJobs, Matchers.is(pushedJobs));

        // when a poll brings back more jobs than the worker has capacity for, which happens when
        // the broker pushes a job while the response is on its way
        gateway.respondWith(TestData.jobs(maxJobsActive));

        // then the jobs it cannot run are handed back right away. Waiting for capacity would hold
        // on to the thread that carries the activation response for a job timeout per job, and
        // that thread carries the rest of the client's requests as well.
        Awaitility.await("Refused jobs should go back to the broker without waiting for capacity")
            .atMost(jobTimeout.dividedBy(3))
            .untilAsserted(
                () ->
                    assertThat(gateway.getFailedJobs())
                        .extracting(FailJobRequest::getJobKey)
                        .contains(1L, 2L, 3L));
      } finally {
        releaseHandlers.countDown();
      }
    }
  }

  @ParameterizedTest
  @EnumSource(Decline.class)
  void shouldFailJobsTheExecutorTurnsDownBackToTheBroker(final Decline decline) {
    // given a worker whose handler executor turns down every job
    final int maxJobsActive = 4;
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = DecliningExecutor.declining(decline);
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(NOOP_JOB_HANDLER)
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .open()) {

      // when the executor turns down the activated jobs
      // then they are handed back so another worker can pick them up right away, saying why
      Awaitility.await("Turned down jobs should be failed back without using up a retry")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> {
                final List<FailJobRequest> failedJobs = gateway.getFailedJobs();
                assertThat(failedJobs)
                    .extracting(FailJobRequest::getJobKey)
                    .contains(0L, 1L, 2L, 3L);
                assertThat(failedJobs)
                    .allSatisfy(
                        request -> {
                          assertThat(request.getRetries()).isEqualTo(TestData.JOB_RETRIES);
                          assertThat(request.getRetryBackOff()).isZero();
                          assertThat(request.getErrorMessage()).isEqualTo(decline.errorMessage);
                        });
              });
    }
  }

  @ParameterizedTest
  @EnumSource(Decline.class)
  void shouldHandAJobBackEvenWhenReportingItAsRefusedThrows(final Decline decline) {
    // given a worker whose handler executor turns down every job, and whose metrics throw whenever
    // a job is reported as refused
    final int maxJobsActive = 4;
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = DecliningExecutor.declining(decline);
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public void jobRefused(final int count) {
            throw new IllegalStateException("simulated metrics failure on refusal");
          }
        };
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(NOOP_JOB_HANDLER)
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .metrics(metrics)
                .open()) {

      // when the executor turns down the activated jobs
      // then they are still handed back: a failing metric must not keep a job out of reach
      Awaitility.await("Turned down jobs should be failed back although reporting them throws")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () ->
                  assertThat(gateway.getFailedJobs())
                      .extracting(FailJobRequest::getJobKey)
                      .contains(0L, 1L, 2L, 3L));
    }
  }

  @ParameterizedTest
  @EnumSource(Decline.class)
  void shouldLeaveAStreamedJobTheExecutorTurnsDownToTheBroker(final Decline decline) {
    // given a worker that streams jobs and whose handler executor turns down every job
    final int maxJobsActive = 4;
    final long streamedJobKey = 777L;
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = DecliningExecutor.declining(decline);
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(NOOP_JOB_HANDLER)
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .streamEnabled(true)
                .open()) {
      Awaitility.await("Stream should be open").until(() -> !gateway.openStreams.isEmpty());

      // when a streamed job is turned down by the handler executor. The push runs the worker's
      // handling inline, so the job has been turned down by the time this returns.
      gateway.pushJob(TestData.job(streamedJobKey));

      // then the worker keeps handing polled jobs back, so the fail path is demonstrably live
      Awaitility.await("Turned down polled jobs should still be handed back")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () -> assertThat(gateway.getFailedJobs()).hasSizeGreaterThanOrEqualTo(maxJobsActive));

      // and the streamed job is left alone, because the broker yields a job whose push fails and a
      // fail command from here would race that yield
      assertThat(gateway.getFailedJobs())
          .extracting(FailJobRequest::getJobKey)
          .doesNotContain(streamedJobKey);
    }
  }

  @Test
  void shouldKeepPollingWhenHandingARefusedJobBackFails() {
    // given a job client that cannot send commands any more, as it would be while shutting down
    final JobClient brokenJobClient = Mockito.mock(JobClient.class);
    Mockito.when(
            brokenJobClient.newFailCommand(
                Mockito.any(io.camunda.client.api.response.ActivatedJob.class)))
        .thenThrow(new IllegalStateException("Client is shutting down"));

    // and a worker whose handler executor refuses every job
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final RecordingJobPoller poller = new RecordingJobPoller();
    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            4,
            scheduler,
            Duration.ofMillis(50),
            brokenJobClient,
            (job, doneCallback) -> doneCallback,
            poller,
            JobStreamer.noop(),
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            command -> {
              throw new RejectedExecutionException("The executor has no capacity");
            },
            WITHIN_ACTIVATION,
            JOB_TIMEOUT)) {

      // when the poller hands over two jobs and handing the first one back to the broker fails
      scheduler.tick(50, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(2));

      // then the worker still finished the poll, so it asks for jobs again
      scheduler.tick(50, TimeUnit.MILLISECONDS);
      assertThat(poller.getPollCount()).isEqualTo(2);
    }
  }

  @ParameterizedTest
  @EnumSource(Decline.class)
  void shouldNotHandBackAJobWhoseHandlerAlreadyRan(final Decline decline) {
    // given a worker whose handler executor runs a job and then turns it down
    final int maxJobsActive = 3;
    final AtomicInteger handledJobs = new AtomicInteger();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = DecliningExecutor.runningThenDeclining(decline);
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler((c, job) -> handledJobs.incrementAndGet())
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .open()) {

      // when the handler has run several rounds of jobs
      Awaitility.await("Handler should run the activated jobs")
          .atMost(Duration.ofSeconds(10))
          .untilAtomic(handledJobs, Matchers.greaterThan(maxJobsActive * 2));

      // then those jobs are left to the handler that ran them. Handing them back would have the
      // broker offer them again, so a job the handler already completed could be run a second time
      assertThat(gateway.getFailedJobs()).isEmpty();
    }
  }

  @ParameterizedTest
  @EnumSource(Decline.class)
  void shouldBackOffWhenTheHandlerExecutorTakesNoJobAtAll(final Decline decline) {
    // given a worker whose handler executor takes no job at all, so that nothing the worker
    // activates ever runs and nothing is left running to prompt the next poll
    final int maxJobsActive = 4;
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = DecliningExecutor.declining(decline);
    gateway.respondWith(TestData.jobs(maxJobsActive));

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(NOOP_JOB_HANDLER)
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .backoffSupplier(prev -> SLOW_POLL_DELAY_IN_MS)
                .open()) {

      // when the worker keeps activating jobs the executor takes none of
      // then it slows down, rather than activating and handing back jobs as fast as it can
      gateway.startMeasuring();
      Awaitility.await("Worker should slow down its polling")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () ->
                  assertThat(gateway.getTimeBetweenLatestPolls())
                      .isGreaterThan(SLOW_POLL_THRESHOLD));
    }
  }

  @Test
  void shouldCloseIfExecutorIsClosed() {
    // given
    final ScheduledExecutorService closedExecutor = Executors.newSingleThreadScheduledExecutor();

    try (final CamundaClient client =
        new CamundaClientImpl(
            new CamundaClientBuilderImpl(),
            channel,
            GatewayGrpc.newStub(channel),
            new JobWorkerExecutors(closedExecutor, true))) {

      final JobWorker jobWorker =
          client
              .newWorker()
              .jobType("t")
              .handler((c, j) -> {})
              .pollInterval(Duration.ofHours(1))
              .streamEnabled(true)
              .open();

      Awaitility.await("We need to wait until the streams have been opened")
          .until(() -> !gateway.openStreams.isEmpty());

      // when
      closedExecutor.shutdownNow();
      gateway.pushJob(TestData.job());

      // then
      Awaitility.await("Worker should be closed after detecting underlying executor is closed")
          .until(jobWorker::isClosed, Matchers.equalTo(true));
    }
  }

  @Test
  void shouldUseJobHandlingExecutorForJobs() {
    // given
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor =
        Mockito.spy(Executors.newSingleThreadExecutor(r -> new Thread(r, "test-executor-")));
    final JobWorkerExecutors executorResource =
        new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true);

    try (final CamundaClient client =
        new CamundaClientImpl(
            new CamundaClientBuilderImpl(),
            channel,
            GatewayGrpc.newStub(channel),
            executorResource)) {

      try (final JobWorker jobWorker =
          client
              .newWorker()
              .jobType("t")
              .handler(
                  (c, j) -> {
                    assertThat(Thread.currentThread().getName()).startsWith("test-executor-");
                  })
              .pollInterval(Duration.ofHours(1))
              .streamEnabled(true)
              .open()) {

        Awaitility.await("We need to wait until the streams have been opened")
            .until(() -> !gateway.openStreams.isEmpty());

        // when
        gateway.pushJob(TestData.job());

        // then
        Awaitility.await("Handler should be invoked")
            .untilAsserted(
                () ->
                    Mockito.verify(jobHandlingExecutor, Mockito.atLeastOnce())
                        .execute(Mockito.any(Runnable.class)));
      }
    }
  }

  @Test
  void shouldKeepPollingAfterAPollThrowsAnError() {
    // given a poller that throws an Error, as a protobuf gencode conflict does
    final ErrorThrowingJobPoller poller = new ErrorThrowingJobPoller();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    try (final JobWorkerImpl ignored =
        workerWith(
            scheduler,
            poller,
            new RecordingJobRunnableFactory(),
            WITHIN_ACTIVATION,
            Mockito.mock(JobClient.class))) {

      // when the worker runs on

      // then the worker polls again, because a lost Error stops it permanently
      Awaitility.await("a poll after the failed one")
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(() -> assertThat(poller.getPollCount()).isGreaterThan(1));
    } finally {
      scheduler.shutdownNow();
    }
  }

  @ParameterizedTest
  @MethodSource("metricsFailures")
  void shouldKeepPollingWhenJobMetricsThrowOnActivation(final Runnable failure) {
    // given metrics that throw for the first job the worker activates, before counting it
    final AtomicBoolean metricsThrew = new AtomicBoolean();
    final AtomicInteger activatedJobs = new AtomicInteger();
    final AtomicInteger refusedJobs = new AtomicInteger();
    final AtomicInteger handledJobs = new AtomicInteger();
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public void jobActivated(final int count) {
            if (metricsThrew.compareAndSet(false, true)) {
              failure.run();
            }
            activatedJobs.addAndGet(count);
          }

          @Override
          public void jobRefused(final int count) {
            refusedJobs.addAndGet(count);
          }

          @Override
          public void jobHandled(final int count) {
            handledJobs.addAndGet(count);
          }
        };
    final List<Long> handledJobKeys = new CopyOnWriteArrayList<>();
    // and no jobs after the first response, so that the counts settle
    gateway.respondOnceWith(TestData.jobs(2));

    // when
    try (final JobWorker ignored =
        client
            .newWorker()
            .jobType("test")
            .handler((c, job) -> handledJobKeys.add(job.getKey()))
            .maxJobsActive(MAX_JOBS_ACTIVE)
            .pollInterval(Duration.ofMillis(POLL_INTERVAL_IN_MS))
            .metrics(metrics)
            .open()) {

      // then
      assertWorkerGetsPastTheFailingJob(handledJobKeys);
      Awaitility.await("the job whose activation failed to be reported is handed back")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(
              () ->
                  assertThat(gateway.getFailedJobs())
                      .filteredOn(request -> request.getJobKey() == 0L)
                      .extracting(FailJobRequest::getErrorMessage)
                      .containsExactly(JobWorkerImpl.FAILED_HAND_OFF_ERROR_MSG));
      // and that job is not reported as refused either, since its activation never was, so that
      // activated minus refused and handled still gives no jobs in flight once the other one is
      // done
      Awaitility.await("the other job is reported as handled")
          .atMost(Duration.ofSeconds(5))
          .untilAsserted(() -> assertThat(handledJobs).hasValue(1));
      assertThat(activatedJobs).as("jobs reported as activated").hasValue(1);
      assertThat(refusedJobs).as("jobs reported as refused").hasValue(0);
    }
  }

  @Test
  void shouldKeepPollingWhenTheHandlerExecutorThrows() {
    // given a handler executor that throws something other than a rejection for the first job
    final ExecutorService jobHandlingExecutor = throwingForTheFirstJob();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final List<Long> handledJobKeys = new CopyOnWriteArrayList<>();
    respondWithJobsAfterAFailingOne();

    // when
    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler((c, job) -> handledJobKeys.add(job.getKey()))
                .maxJobsActive(MAX_JOBS_ACTIVE)
                .pollInterval(Duration.ofMillis(POLL_INTERVAL_IN_MS))
                .open()) {

      // then
      assertWorkerGetsPastTheFailingJob(handledJobKeys);
    }
  }

  @ParameterizedTest
  @MethodSource("metricsFailures")
  void shouldKeepPollingWhenJobMetricsThrowWhileHandingAJobBack(final Runnable failure) {
    // given a handler executor that throws for the first job, and metrics that throw when that job
    // is reported as refused, so that the failure escapes the worker's own handling of it
    final ExecutorService jobHandlingExecutor = throwingForTheFirstJob();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final AtomicBoolean refusalThrew = new AtomicBoolean();
    final JobWorkerMetrics metrics =
        new JobWorkerMetrics() {
          @Override
          public void jobRefused(final int count) {
            if (refusalThrew.compareAndSet(false, true)) {
              failure.run();
            }
          }
        };
    final List<Long> handledJobKeys = new CopyOnWriteArrayList<>();
    respondWithJobsAfterAFailingOne();

    // when
    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler((c, job) -> handledJobKeys.add(job.getKey()))
                .maxJobsActive(MAX_JOBS_ACTIVE)
                .pollInterval(Duration.ofMillis(POLL_INTERVAL_IN_MS))
                .metrics(metrics)
                .open()) {

      // then
      assertWorkerGetsPastTheFailingJob(handledJobKeys);
    }
  }

  @Test
  void shouldRunAJobThatIsStillWithinItsActivation() {
    // given a worker whose handler threads are free, so that a job starts as soon as it arrives
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();

    try (final JobWorkerImpl ignored =
        workerWith(scheduler, poller, handlers, WITHIN_ACTIVATION, Mockito.mock(JobClient.class))) {

      // when the poller hands over a job
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(1));

      // then its handler runs
      assertThat(handlers.getRanJobKeys()).containsExactly(0L);
    }
  }

  @Test
  void shouldNotRunAJobThatWaitedOutItsActivation() {
    // given a worker whose jobs wait for a free handler thread for longer than the timeout they
    // were activated with
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();

    try (final JobWorkerImpl ignored =
        workerWith(
            scheduler,
            poller,
            handlers,
            clockPastEveryActivation(),
            Mockito.mock(JobClient.class))) {

      // when the poller hands over a job
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(1));

      // then the handler does not run: the broker may have offered the job to another worker
      // already, so running it would do the same work twice and end in a rejected completion
      assertThat(handlers.getRanJobKeys()).isEmpty();
    }
  }

  @Test
  void shouldRunOnlyTheHeadOfABatchThatStartsWithinItsActivation() {
    // given real deadlines on a clock the test moves, rather than a fixed verdict, so that moving
    // the check away from the arrival point would show up here
    final TestNanoClock clock = new TestNanoClock();
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();

    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            JobStreamer.noop(),
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            handlerThreads::execute,
            clock,
            JOB_TIMEOUT)) {

      // and a whole batch queued for a free handler thread
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(MAX_JOBS_ACTIVE));

      // when the first two get a thread straight away
      handlerThreads.runNext(2);

      // and the rest only get one after the activation they arrived with has run out
      clock.advance(JOB_TIMEOUT);
      handlerThreads.runQueued();

      // then the head ran and the tail was dropped, rather than running long after the broker gave
      // up on it
      assertThat(handlers.getRanJobKeys()).containsExactly(0L, 1L);
    }
  }

  @Test
  void shouldFreeTheCapacityOfAJobThatWaitedOutItsActivation() {
    // given a worker whose jobs all wait out their activation
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();

    try (final JobWorkerImpl ignored =
        workerWith(
            scheduler,
            poller,
            handlers,
            clockPastEveryActivation(),
            Mockito.mock(JobClient.class))) {

      // when a whole batch of them is dropped
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(MAX_JOBS_ACTIVE));

      // then the worker asks for a full batch again, so a dropped job never takes up capacity for
      // good, which is what would stop the worker from ever polling again
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      assertThat(poller.getPollCount()).isGreaterThan(1);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(MAX_JOBS_ACTIVE);
    }
  }

  @Test
  void shouldFreeTheCapacityOfAJobThatWaitedOutItsActivationOnlyOnce() {
    // given a worker whose executor reports every job as refused after taking it, which is what a
    // saturated pool with a caller-runs policy does while it is shutting down
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();

    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            JobStreamer.noop(),
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            command -> {
              command.run();
              throw new RejectedExecutionException("Command ran here, but capacity ran out");
            },
            clockPastEveryActivation(),
            JOB_TIMEOUT)) {

      // when a whole batch is both dropped for having waited out its activation and reported as
      // refused, so that both paths are taken for the same job
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(MAX_JOBS_ACTIVE));

      // then each job gave its capacity back exactly once. Giving it back twice would have the
      // worker ask the broker for more jobs than it is allowed to run at a time.
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(MAX_JOBS_ACTIVE);
    }
  }

  @Test
  void shouldNotHandBackAJobThatWaitedOutItsActivation() {
    // given a worker whose jobs all wait out their activation
    final JobClient jobClient = Mockito.mock(JobClient.class);
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();

    try (final JobWorkerImpl ignored =
        workerWith(scheduler, poller, handlers, clockPastEveryActivation(), jobClient)) {

      // when a job is dropped
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(1));

      // then the worker does not fail it back to the broker. Its activation is over, so the job may
      // already belong to another worker, and failing it by key would take it away from them.
      Mockito.verify(jobClient, Mockito.never())
          .newFailCommand(Mockito.any(io.camunda.client.api.response.ActivatedJob.class));
    }
  }

  @Test
  void shouldFreeTheExecutorCapacityOfAStreamedJobThatWaitedOutItsActivation() {
    // given a worker whose handler threads are all busy, and the real executor, since it is the
    // executor rather than the worker that holds a pushed job's capacity
    final TestNanoClock clock = new TestNanoClock();
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, JOB_TIMEOUT);

    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            streamer,
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            executor,
            clock,
            JOB_TIMEOUT)) {

      // and a pushed job waiting for a handler thread, holding capacity the next poll is sized from
      streamer.push(STREAMED_JOB_KEY_OFFSET);
      assertThat(executor.freeCapacity()).isEqualTo(MAX_JOBS_ACTIVE - 1);

      // when a handler thread frees up and the job is dropped for having waited out its activation
      clock.advance(JOB_TIMEOUT);
      handlerThreads.runQueued();

      // then the capacity it held is back and the worker asks for a full batch. Nothing on the drop
      // path hands it back by name: a pushed job takes no capacity slot of the worker's own, so the
      // give-back is the executor's alone, and a leak here would shrink every later poll.
      assertThat(handlers.getRanJobKeys()).isEmpty();
      assertThat(executor.freeCapacity()).isEqualTo(MAX_JOBS_ACTIVE);
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(MAX_JOBS_ACTIVE);
    }
  }

  @Test
  void shouldSizePollsToItsFreeCapacityWithoutStreaming() {
    // given a polling worker with no stream, handing its jobs to handler threads that stay busy, so
    // the capacity those jobs take is all the next poll has to work with
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, JOB_TIMEOUT);

    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            JobStreamer.noop(),
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            executor,
            new TestNanoClock(),
            JOB_TIMEOUT)) {

      // when a poll brings back part of a batch and those jobs sit on the busy handler threads
      final int takenJobs = 2;
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(takenJobs));

      // then the next poll asks only for the capacity those jobs left. The executor's slots are the
      // worker's only count of the work it has in flight, without a parallel counter to keep in
      // step: a job this worker polls for takes a slot the same way a pushed job does.
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      assertThat(handlers.getRanJobKeys()).isEmpty();
      assertThat(executor.freeCapacity()).isEqualTo(MAX_JOBS_ACTIVE - takenJobs);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(MAX_JOBS_ACTIVE - takenJobs);
    }
  }

  @Test
  void shouldPollAgainAsSoonAsAHandlerFreesCapacity() {
    // given a polling worker filled to capacity, with every job it took sitting on a busy handler
    // thread, so no capacity is free and nothing is scheduled to poll
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, JOB_TIMEOUT);

    try (final JobWorkerImpl ignored =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            JobStreamer.noop(),
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            executor,
            new TestNanoClock(),
            JOB_TIMEOUT)) {

      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(TestData.jobs(MAX_JOBS_ACTIVE));
      assertThat(executor.freeCapacity()).isZero();
      final int pollsWhileFull = poller.getPollCount();

      // when a single handler thread finishes, without the scheduler running a scheduled poll
      handlerThreads.runNext(1);

      // then the freed slot drives a poll right away for the one job it now has room for, rather
      // than the worker waiting out a poll interval before it asks again
      assertThat(poller.getPollCount()).isEqualTo(pollsWhileFull + 1);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(1);
    }
  }

  @Test
  void shouldNotReportClosedWhilePushedJobsAreStillInFlight() {
    // given a worker with a pushed job sitting on a busy handler thread, holding one of its slots
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, JOB_TIMEOUT);
    final JobWorkerImpl worker =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            handlers,
            poller,
            streamer,
            delay -> delay,
            delay -> delay,
            JobWorkerMetrics.noop(),
            executor,
            new TestNanoClock(),
            JOB_TIMEOUT);
    streamer.push(STREAMED_JOB_KEY_OFFSET);
    assertThat(executor.freeCapacity()).isEqualTo(MAX_JOBS_ACTIVE - 1);

    // when the worker is asked to close while that job is still running
    worker.close();

    // then it does not report itself closed yet: a pushed job holds an executor slot, and the
    // worker is not done until every slot is back, since that slot is part of the same count the
    // poll budget is drawn from
    assertThat(worker.isClosed()).isFalse();

    // and once the job finishes and gives its slot back, the worker reports closed
    handlerThreads.runQueued();
    assertThat(executor.freeCapacity()).isEqualTo(MAX_JOBS_ACTIVE);
    assertThat(worker.isClosed()).isTrue();
  }

  @Test
  void shouldNotBackOffWhenPollFailsAfterClose() {
    // given
    final RecordingJobPoller poller = new RecordingJobPoller();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final AtomicInteger backoffs = new AtomicInteger();
    final JobWorkerImpl worker =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            new RecordingJobRunnableFactory(),
            poller,
            new RecordingJobStreamer(),
            delay -> {
              backoffs.incrementAndGet();
              return delay;
            },
            delay -> delay,
            JobWorkerMetrics.noop(),
            new BlockingExecutor(new BusyHandlerThreads(), MAX_JOBS_ACTIVE, JOB_TIMEOUT),
            new TestNanoClock(),
            JOB_TIMEOUT);
    scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
    assertThat(poller.hasPollInFlight()).isTrue();

    // when
    worker.close();
    assertThat(worker.isClosed()).isFalse();
    poller.failPoll(new StatusRuntimeException(Status.UNAVAILABLE));

    // then
    assertThat(worker.isClosed()).isTrue();
    assertThat(backoffs).hasValue(0);
    assertThat(scheduler.isIdle()).isTrue();
  }

  @Test
  void shouldNotBackOffWhenPollReturnsRefusedJobsAfterClose() {
    // given
    final RecordingJobPoller poller = new RecordingJobPoller();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final AtomicInteger backoffs = new AtomicInteger();
    final JobWorkerImpl worker =
        new JobWorkerImpl(
            MAX_JOBS_ACTIVE,
            scheduler,
            Duration.ofMillis(POLL_INTERVAL_IN_MS),
            Mockito.mock(JobClient.class),
            new RecordingJobRunnableFactory(),
            poller,
            new RecordingJobStreamer(),
            delay -> {
              backoffs.incrementAndGet();
              return delay;
            },
            delay -> delay,
            JobWorkerMetrics.noop(),
            new BlockingExecutor(
                DecliningExecutor.declining(Decline.REFUSES), MAX_JOBS_ACTIVE, JOB_TIMEOUT),
            new TestNanoClock(),
            JOB_TIMEOUT);
    scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
    assertThat(poller.hasPollInFlight()).isTrue();

    // when
    worker.close();
    assertThat(worker.isClosed()).isFalse();
    poller.handOverJobs(TestData.jobs(MAX_JOBS_ACTIVE));

    // then
    assertThat(worker.isClosed()).isTrue();
    assertThat(backoffs).hasValue(0);
    assertThat(scheduler.isIdle()).isTrue();
  }

  @Test
  void shouldLetPushedJobsUseEverySlotWhileThePollFindsNoBacklog() {
    // given a streaming worker that could reserve one of its four slots for the poll, whose poll
    // comes back empty, as it does for a worker that keeps up with the jobs pushed to it
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      poller.handOverJobs(Collections.emptyList());

      // when the broker pushes as many jobs as the worker has slots
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }

      // then every one of them takes a slot and runs: with no backlog for the poll to drain,
      // nothing is kept back from the push path
      assertThat(executor.freeCapacity()).isZero();
      handlerThreads.runQueued();
      assertThat(handlers.getRanJobKeys())
          .containsExactly(
              STREAMED_JOB_KEY_OFFSET,
              STREAMED_JOB_KEY_OFFSET + 1,
              STREAMED_JOB_KEY_OFFSET + 2,
              STREAMED_JOB_KEY_OFFSET + 3);
    }
  }

  @Test
  void shouldRunAPolledJobInTheReservedSlotOncePushedJobsCrowdThePollOut() {
    // given a streaming worker with one of its four slots reservable for the poll
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      // and a poll sized to every slot, whose slots pushed jobs take while it is on the wire, so
      // the jobs it brings back are refused: the starvation the reserved lane is there to stop
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }
      poller.handOverJobs(TestData.jobs(2));
      assertThat(executor.freeCapacity()).isZero();

      // when a pushed job finishes, which frees a slot and sends a poll for it, and the broker
      // pushes another job before that poll comes back with a job from the backlog
      handlerThreads.runNext(1);
      assertThat(poller.getLastRequestedJobCount()).isEqualTo(1);
      final long latePushedJobKey = STREAMED_JOB_KEY_OFFSET + MAX_JOBS_ACTIVE;
      streamer.push(latePushedJobKey);
      final long polledJobKey = 200L;
      poller.handOverJobs(Collections.singletonList(TestData.job(polledJobKey)));

      // then the polled job got the freed slot rather than the pushed one, since the refusals told
      // the worker the poll is starved
      handlerThreads.runQueued();
      assertThat(handlers.getRanJobKeys()).contains(polledJobKey).doesNotContain(latePushedJobKey);
    }
  }

  @Test
  void shouldNotReserveThePollLaneForAPollWhoseJobsAllGotASlot() {
    // given a streaming worker with one of its four slots reservable for the poll
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      // when a poll returns a job that gets a slot, for example one that timed out elsewhere,
      // which the broker only hands to pollers and never pushes
      answerThePoll(scheduler, poller, TestData.jobs(1));
      handlerThreads.runQueued();

      // then nothing is kept back from the push path, since the poll was not starved
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }
      assertThat(executor.freeCapacity()).isZero();
    }
  }

  @Test
  void shouldNotReserveThePollLaneForAPollWhoseJobFailedToReachItsHandler() {
    // given a streaming worker with one of its four slots reservable for the poll, whose handler
    // threads fail to take the first job they are given
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final AtomicBoolean handlerThreadsFailed = new AtomicBoolean();
    final Executor failingOnceHandlerThreads =
        command -> {
          if (handlerThreadsFailed.compareAndSet(false, true)) {
            throw new IllegalStateException("simulated executor failure");
          }
          handlerThreads.execute(command);
        };
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(failingOnceHandlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      // when a poll returns a job that fails to reach its handler
      answerThePoll(scheduler, poller, TestData.jobs(1));

      // then nothing is kept back from the push path: unlike a refusal, the failure does not show
      // that pushed jobs took the slots the poll was sized for
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }
      assertThat(executor.freeCapacity()).isZero();
    }
  }

  @Test
  void shouldReleaseThePollLaneOnlyOnTheThirdPollInARowWithoutRefusal() {
    // given a streaming worker with one of its four slots reservable for the poll, whose poll was
    // starved, so the push path is kept to three slots
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);

      // when the next two polls get their slot, which is what the reserved lane is for
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 200L);
      final int keptAfterOnePoll = slotsKeptFromThePushPath(streamer, executor, handlerThreads);
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 201L);
      final int keptAfterTwoPolls = slotsKeptFromThePushPath(streamer, executor, handlerThreads);

      // then the lane stays reserved: a poll or two that got their slot do not show the contention
      // is over, and releasing the lane right away would let the push path starve the poll again
      assertThat(keptAfterOnePoll).isEqualTo(1);
      assertThat(keptAfterTwoPolls).isEqualTo(1);

      // and the third poll in a row that gets its slot gives the push path every slot back
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 202L);
      assertThat(slotsKeptFromThePushPath(streamer, executor, handlerThreads)).isZero();
    }
  }

  @Test
  void shouldCountThePollsWithoutRefusalAgainAfterARefusal() {
    // given a streaming worker with one of its four slots reservable for the poll, whose poll was
    // starved, and whose next two polls got their slot, one short of releasing the lane
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 200L);
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 201L);

      // when the poll is starved again, then gets its slot twice more
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 202L);
      answerAPollWithoutRefusal(scheduler, poller, handlerThreads, 203L);

      // then the lane stays reserved: the refusal shows the contention is back, so the polls that
      // got their slot before it no longer count towards releasing the lane
      assertThat(slotsKeptFromThePushPath(streamer, executor, handlerThreads)).isEqualTo(1);
    }
  }

  @Test
  void shouldGiveThePushPathEverySlotBackOnceThePollComesBackEmpty() {
    // given a streaming worker with one of its four slots reservable for the poll, whose poll was
    // starved, so the push path is kept to three slots
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }
      assertThat(executor.freeCapacity()).isEqualTo(1);

      // when the next poll finds the backlog drained
      answerThePoll(scheduler, poller, Collections.emptyList());

      // then the push path can take the slot that was kept for the poll
      final long nextPushedJobKey = STREAMED_JOB_KEY_OFFSET + MAX_JOBS_ACTIVE;
      streamer.push(nextPushedJobKey);
      assertThat(executor.freeCapacity()).isZero();
      handlerThreads.runQueued();
      assertThat(handlers.getRanJobKeys()).contains(nextPushedJobKey);
    }
  }

  @Test
  void shouldGiveThePushPathEverySlotBackWhenAPollFails() {
    // given a streaming worker with one of its four slots reservable for the poll, whose poll was
    // starved, so the push path is kept to three slots
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);

      // when the next poll fails, for example because only the poll's REST path is down while the
      // gRPC stream keeps pushing
      poller.failPoll(new StatusRuntimeException(Status.UNAVAILABLE));

      // then the push path can take the slot kept for the poll, since no poll can fill it while
      // polls fail
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(STREAMED_JOB_KEY_OFFSET + i);
      }
      assertThat(executor.freeCapacity()).isZero();
    }
  }

  @Test
  void shouldGiveThePushPathEverySlotBackWhenThePollOnlyFindsJobsThePushPathOverflowed() {
    // given a streaming worker with one of its four slots reservable for the poll, whose poll was
    // starved, so the push path is kept to three slots
    final RecordingJobPoller poller = new RecordingJobPoller();
    final RecordingJobRunnableFactory handlers = new RecordingJobRunnableFactory();
    final DeterministicScheduler scheduler = new AlwaysRunningDeterministicScheduler();
    final BusyHandlerThreads handlerThreads = new BusyHandlerThreads();
    final RecordingJobStreamer streamer = new RecordingJobStreamer();
    final BlockingExecutor executor =
        new BlockingExecutor(handlerThreads, MAX_JOBS_ACTIVE, PUSH_WAIT, 1);

    try (final JobWorkerImpl ignored =
        streamingWorkerWith(scheduler, poller, handlers, streamer, executor)) {
      reservePollLaneThroughRefusals(scheduler, poller, streamer, handlerThreads);

      // when the broker pushes as many jobs as the worker has slots, a load the push path could
      // carry on its own, for several rounds; whenever the lane keeps the last push out, the broker
      // yields that job, and the poll on the wire finds it, without a single refusal
      final int rounds = 5;
      long nextKey = STREAMED_JOB_KEY_OFFSET;
      for (int round = 0; round < rounds; round++) {
        for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
          streamer.push(nextKey + i);
        }
        final boolean lastPushWasKeptOut = executor.freeCapacity() > 0;
        if (lastPushWasKeptOut) {
          final long yieldedJobKey = nextKey + MAX_JOBS_ACTIVE - 1;
          answerThePoll(scheduler, poller, Collections.singletonList(TestData.job(yieldedJobKey)));
        }
        handlerThreads.runQueued();
        nextKey += MAX_JOBS_ACTIVE;
      }

      // then the lane is released, since the poll was not starved anymore: the jobs it found were
      // only the ones the lane itself kept from the push path, so the push path gets every slot
      // back
      // for the same load
      final List<Long> lastPushedJobKeys = new ArrayList<>();
      for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
        streamer.push(nextKey + i);
        lastPushedJobKeys.add(nextKey + i);
      }
      handlerThreads.runQueued();
      assertThat(handlers.getRanJobKeys()).containsAll(lastPushedJobKeys);
    }
  }

  @Test
  void shouldBoundANonStreamingWorkerToItsMaxJobsActive() {
    // given a non-streaming worker whose handlers all block, so every slot it has is taken
    final int maxJobsActive = 4;
    final CountDownLatch releaseHandlers = new CountDownLatch(1);
    final AtomicInteger runningJobs = new AtomicInteger();
    final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    final ExecutorService jobHandlingExecutor = Executors.newFixedThreadPool(maxJobsActive);

    try (final CamundaClient client =
            new CamundaClientImpl(
                new CamundaClientBuilderImpl().preferRestOverGrpc(false).build().getConfiguration(),
                channel,
                GatewayGrpc.newStub(channel),
                new JobWorkerExecutors(scheduler, true, jobHandlingExecutor, true));
        final JobWorker ignored =
            client
                .newWorker()
                .jobType("test")
                .handler(
                    (c, job) -> {
                      runningJobs.incrementAndGet();
                      Uninterruptibles.awaitUninterruptibly(releaseHandlers);
                    })
                .maxJobsActive(maxJobsActive)
                .pollInterval(Duration.ofMillis(50))
                .streamEnabled(false)
                .open()) {

      try {
        // when a poll fills every slot with a blocked handler
        gateway.respondWith(TestData.jobs(maxJobsActive));
        Awaitility.await("Every slot should be taken by a blocked handler")
            .untilAtomic(runningJobs, Matchers.is(maxJobsActive));
        final int pollsBeforeItIsFull = gateway.getRequestedJobCounts().size();

        // then it stops asking for jobs it has no room to run. Only the executor bounds a
        // non-streaming worker now that the worker keeps no count of its own, so a builder that
        // wired the raw executor instead would keep asking for a full batch every poll interval.
        Awaitility.await("A full non-streaming worker should stop asking for jobs")
            .pollDelay(Duration.ofMillis(500))
            .atMost(Duration.ofSeconds(10))
            .untilAsserted(
                () ->
                    assertThat(gateway.getRequestedJobCounts())
                        .hasSizeLessThanOrEqualTo(pollsBeforeItIsFull + 1));
      } finally {
        releaseHandlers.countDown();
      }
    }
  }

  /**
   * What a faulty {@link JobWorkerMetrics} implementation may throw: a bug of its own, or an {@link
   * Error} from a dependency version it was not built against.
   */
  private static Stream<Named<Runnable>> metricsFailures() {
    return Stream.of(
        Named.of(
            "RuntimeException",
            () -> {
              throw new IllegalStateException("simulated metrics failure");
            }),
        Named.of(
            "Error",
            () -> {
              throw new NoSuchMethodError("simulated metrics dependency version skew");
            }),
        Named.of(
            "undeclared checked exception",
            () -> sneakyThrow(new IOException("simulated metrics backend failure"))));
  }

  /** A handler executor that throws something other than a rejection for the first job only. */
  private static ExecutorService throwingForTheFirstJob() {
    final AtomicBoolean threw = new AtomicBoolean();
    return new ThreadPoolExecutor(
        MAX_JOBS_ACTIVE, MAX_JOBS_ACTIVE, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>()) {
      @Override
      public void execute(final Runnable command) {
        if (threw.compareAndSet(false, true)) {
          throw new IllegalStateException("simulated executor failure");
        }
        super.execute(command);
      }
    };
  }

  /**
   * The first poll gets jobs 0 and 1, where job 0 is the one that fails to dispatch. Later polls
   * get jobs 10 and 11, so a handled job 1 can only come from the first response.
   */
  private void respondWithJobsAfterAFailingOne() {
    gateway.respondOnceWith(TestData.jobs(2));
    gateway.respondWith(Arrays.asList(TestData.job(10), TestData.job(11)));
  }

  private void assertWorkerGetsPastTheFailingJob(final List<Long> handledJobKeys) {
    Awaitility.await("the rest of the first response, and a poll after it")
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertSoftly(
                    softly -> {
                      softly
                          .assertThat(handledJobKeys)
                          .as("handled the job after the failing one in the same response")
                          .contains(1L);
                      softly
                          .assertThat(gateway.getRequestedJobCounts())
                          .as("polled again after the response with the failing job")
                          .hasSizeGreaterThan(1);
                    }));
  }

  private JobWorkerImpl streamingWorkerWith(
      final ScheduledExecutorService scheduler,
      final JobPoller poller,
      final JobRunnableFactory handlers,
      final JobStreamer streamer,
      final JobExecutor executor) {
    return new JobWorkerImpl(
        MAX_JOBS_ACTIVE,
        scheduler,
        Duration.ofMillis(POLL_INTERVAL_IN_MS),
        Mockito.mock(JobClient.class),
        handlers,
        poller,
        streamer,
        delay -> delay,
        delay -> delay,
        JobWorkerMetrics.noop(),
        executor,
        new TestNanoClock(),
        JOB_TIMEOUT);
  }

  private JobWorkerImpl workerWith(
      final ScheduledExecutorService scheduler,
      final JobPoller poller,
      final JobRunnableFactory handlers,
      final LongSupplier nanoClock,
      final JobClient jobClient) {
    return new JobWorkerImpl(
        MAX_JOBS_ACTIVE,
        scheduler,
        Duration.ofMillis(POLL_INTERVAL_IN_MS),
        jobClient,
        handlers,
        poller,
        JobStreamer.noop(),
        delay -> delay,
        delay -> delay,
        JobWorkerMetrics.noop(),
        Runnable::run,
        nanoClock,
        JOB_TIMEOUT);
  }

  /**
   * A monotonic clock that jumps a whole timeout on every reading, so that every job it measures
   * has already waited out its activation by the time the handler would start, whatever moment the
   * check happens to fall on.
   */
  private static LongSupplier clockPastEveryActivation() {
    final AtomicLong nanos = new AtomicLong();
    return () -> nanos.getAndAdd(JOB_TIMEOUT.toNanos() + 1);
  }

  /**
   * Pushes jobs on the open stream from another thread, since a worker that has no capacity left
   * makes the pushing thread wait for it.
   */
  private void pushJobsInBackground(final int numberOfJobs) {
    new Thread(
            () -> {
              for (int i = 0; i < numberOfJobs; i++) {
                gateway.pushJob(TestData.job(STREAMED_JOB_KEY_OFFSET + i));
              }
            })
        .start();
  }

  /**
   * Starves a poll the way the reserved lane is there to stop, so the worker reserves it: the poll
   * goes out sized to every slot, pushed jobs take those slots while it is on the wire, and the
   * jobs it brings back are refused. Every slot is free again afterwards, with the next poll on the
   * wire.
   */
  private static void reservePollLaneThroughRefusals(
      final DeterministicScheduler scheduler,
      final RecordingJobPoller poller,
      final RecordingJobStreamer streamer,
      final BusyHandlerThreads handlerThreads) {
    if (!poller.hasPollInFlight()) {
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
    }
    for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
      streamer.push(STARVING_PUSH_JOB_KEY_OFFSET + i);
    }
    poller.handOverJobs(TestData.jobs(2));
    handlerThreads.runQueued();
    assertThat(poller.hasPollInFlight()).as("the next poll is on the wire").isTrue();
  }

  /** Answers the poll on the wire with the given jobs, sending one first if none is out. */
  private static void answerThePoll(
      final DeterministicScheduler scheduler,
      final RecordingJobPoller poller,
      final List<ActivatedJob> jobs) {
    if (!poller.hasPollInFlight()) {
      scheduler.tick(POLL_INTERVAL_IN_MS, TimeUnit.MILLISECONDS);
    }
    assertThat(poller.hasPollInFlight()).as("a poll is on the wire").isTrue();
    poller.handOverJobs(jobs);
  }

  /** Answers the poll on the wire with one job that fits, and lets it finish. */
  private static void answerAPollWithoutRefusal(
      final DeterministicScheduler scheduler,
      final RecordingJobPoller poller,
      final BusyHandlerThreads handlerThreads,
      final long jobKey) {
    answerThePoll(scheduler, poller, Collections.singletonList(TestData.job(jobKey)));
    handlerThreads.runQueued();
  }

  /**
   * Pushes a job for every slot and returns how many slots the push path could not take, which is
   * the size of the reserved poll lane. The pushed jobs finish afterwards, so every slot is free
   * again.
   */
  private static int slotsKeptFromThePushPath(
      final RecordingJobStreamer streamer,
      final BlockingExecutor executor,
      final BusyHandlerThreads handlerThreads) {
    for (int i = 0; i < MAX_JOBS_ACTIVE; i++) {
      streamer.push(STREAMED_JOB_KEY_OFFSET + i);
    }
    final int keptSlots = executor.freeCapacity();
    handlerThreads.runQueued();
    return keptSlots;
  }

  private Integer lastRequestedJobCount() {
    final List<Integer> requestedJobCounts = gateway.getRequestedJobCounts();
    return requestedJobCounts.isEmpty()
        ? null
        : requestedJobCounts.get(requestedJobCounts.size() - 1);
  }

  /** Records the jobs whose handler ran, and reports each one as done straight away. */
  private static final class RecordingJobRunnableFactory implements JobRunnableFactory {
    private final List<Long> ranJobKeys = Collections.synchronizedList(new ArrayList<>());

    @Override
    public Runnable create(
        final io.camunda.client.api.response.ActivatedJob job, final Runnable doneCallback) {
      return () -> {
        ranJobKeys.add(job.getKey());
        doneCallback.run();
      };
    }

    private List<Long> getRanJobKeys() {
      return ranJobKeys;
    }
  }

  /** The ways a job handler executor turns down a job, which the worker handles alike. */
  private enum Decline {
    /** It has no capacity left for the job. */
    REFUSES(JobWorkerImpl.RETURN_JOB_ERROR_MSG) {
      @Override
      RuntimeException exception() {
        return new RejectedExecutionException("simulated refusal: the executor is out of capacity");
      }
    },
    /** It fails to take the job, for example because it is in a broken state. */
    THROWS(JobWorkerImpl.FAILED_HAND_OFF_ERROR_MSG) {
      @Override
      RuntimeException exception() {
        return new IllegalStateException("simulated executor failure");
      }
    };

    /** What a polled job that was turned down this way is failed back to the broker with. */
    private final String errorMessage;

    Decline(final String errorMessage) {
      this.errorMessage = errorMessage;
    }

    abstract RuntimeException exception();
  }

  /** An executor that turns down every command with the exception of the given {@link Decline}. */
  private static final class DecliningExecutor extends AbstractExecutorService {
    private final Decline decline;
    private final boolean runsCommandsFirst;

    private DecliningExecutor(final Decline decline, final boolean runsCommandsFirst) {
      this.decline = decline;
      this.runsCommandsFirst = runsCommandsFirst;
    }

    private static DecliningExecutor declining(final Decline decline) {
      return new DecliningExecutor(decline, false);
    }

    /**
     * Runs each command on the calling thread before turning it down. A saturated {@link
     * java.util.concurrent.ThreadPoolExecutor} using {@link
     * java.util.concurrent.ThreadPoolExecutor.CallerRunsPolicy} refuses this way when it is shut
     * down while the caller is running the command.
     */
    private static DecliningExecutor runningThenDeclining(final Decline decline) {
      return new DecliningExecutor(decline, true);
    }

    @Override
    public void shutdown() {}

    @Override
    public List<Runnable> shutdownNow() {
      return Collections.emptyList();
    }

    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }

    @Override
    public boolean awaitTermination(final long timeout, final TimeUnit unit) {
      return true;
    }

    @Override
    public void execute(final Runnable command) {
      if (runsCommandsFirst) {
        command.run();
      }
      throw decline.exception();
    }
  }

  /**
   * A scheduler that runs tasks only when the test tells it to. {@link DeterministicScheduler}
   * refuses to answer whether it was shut down, while the worker asks that question whenever the
   * handler executor refuses a job, so the answer is supplied here.
   */
  private static final class AlwaysRunningDeterministicScheduler extends DeterministicScheduler {
    @Override
    public boolean isShutdown() {
      return false;
    }

    @Override
    public boolean isTerminated() {
      return false;
    }
  }

  /** Handler threads that are all busy until the test lets a command run. */
  private static final class BusyHandlerThreads implements Executor {
    private final Queue<Runnable> queued = new ArrayDeque<>();

    @Override
    public void execute(final Runnable command) {
      queued.add(command);
    }

    private void runNext(final int count) {
      for (int i = 0; i < count && !queued.isEmpty(); i++) {
        queued.poll().run();
      }
    }

    private void runQueued() {
      while (!queued.isEmpty()) {
        queued.poll().run();
      }
    }
  }

  /** A monotonic clock the test moves by hand, so that no test has to wait for real time. */
  private static final class TestNanoClock implements LongSupplier {
    private long nanos;

    @Override
    public long getAsLong() {
      return nanos;
    }

    private void advance(final Duration duration) {
      nanos += duration.toNanos();
    }
  }

  /** A stream the test pushes jobs onto, capturing the worker's handler as the real one would. */
  private static final class RecordingJobStreamer implements JobStreamer {
    private final JsonMapper jsonMapper = new CamundaObjectMapper();
    private final AtomicReference<Consumer<io.camunda.client.api.response.ActivatedJob>> consumer =
        new AtomicReference<>();

    @Override
    public void close() {}

    @Override
    public boolean isOpen() {
      return true;
    }

    @Override
    public void openStreamer(
        final Consumer<io.camunda.client.api.response.ActivatedJob> jobConsumer) {
      consumer.set(jobConsumer);
    }

    private void push(final long jobKey) {
      consumer.get().accept(new ActivatedJobImpl(jsonMapper, TestData.job(jobKey)));
    }
  }

  /** Throws an {@link Error} on the first poll, and counts the polls. */
  private static final class ErrorThrowingJobPoller implements JobPoller {
    private final AtomicInteger pollCount = new AtomicInteger();

    @Override
    public void poll(
        final int maxJobsToActivate,
        final Consumer<io.camunda.client.api.response.ActivatedJob> jobConsumer,
        final IntConsumer doneCallback,
        final Consumer<Throwable> errorCallback,
        final BooleanSupplier openSupplier) {
      if (pollCount.incrementAndGet() == 1) {
        throw new NoSuchMethodError("simulated protobuf gencode/runtime version skew");
      }
    }

    private int getPollCount() {
      return pollCount.get();
    }
  }

  /**
   * Hands the jobs over the way the real poller does: from a callback of the request future rather
   * than from the call to {@link #poll}. Anything thrown while handing a job over therefore ends up
   * in that future, where nobody looks at it, instead of reaching the worker.
   */
  private static final class RecordingJobPoller implements JobPoller {
    private final JsonMapper jsonMapper = new CamundaObjectMapper();
    private final AtomicInteger pollCount = new AtomicInteger();
    private final AtomicInteger answeredPollCount = new AtomicInteger();
    private final AtomicInteger lastRequestedJobCount = new AtomicInteger();
    private final AtomicReference<Consumer<io.camunda.client.api.response.ActivatedJob>>
        jobConsumer = new AtomicReference<>();
    private final AtomicReference<IntConsumer> doneCallback = new AtomicReference<>();
    private final AtomicReference<Consumer<Throwable>> errorCallback = new AtomicReference<>();

    @Override
    public void poll(
        final int maxJobsToActivate,
        final Consumer<io.camunda.client.api.response.ActivatedJob> jobConsumer,
        final IntConsumer doneCallback,
        final Consumer<Throwable> errorCallback,
        final BooleanSupplier openSupplier) {
      pollCount.incrementAndGet();
      lastRequestedJobCount.set(maxJobsToActivate);
      this.jobConsumer.set(jobConsumer);
      this.doneCallback.set(doneCallback);
      this.errorCallback.set(errorCallback);
    }

    private int getPollCount() {
      return pollCount.get();
    }

    private int getLastRequestedJobCount() {
      return lastRequestedJobCount.get();
    }

    private boolean hasPollInFlight() {
      return pollCount.get() > answeredPollCount.get();
    }

    private void handOverJobs(final List<ActivatedJob> jobs) {
      answeredPollCount.incrementAndGet();
      CompletableFuture.completedFuture(jobs)
          .thenApply(
              activatedJobs -> {
                activatedJobs.forEach(
                    job -> jobConsumer.get().accept(new ActivatedJobImpl(jsonMapper, job)));
                doneCallback.get().accept(activatedJobs.size());
                return null;
              });
    }

    private void failPoll(final Throwable error) {
      answeredPollCount.incrementAndGet();
      errorCallback.get().accept(error);
    }
  }

  /**
   * This mocked gateway is able to record metrics on polling for new jobs and easily switch how it
   * responds to polling.
   *
   * <ul>
   *   Due to the concurrent nature of the test setup and the job worker, 2 lock objects are used:
   *   <li>responsesLock to lock access to the mocking of responses objects for test setup;
   *   <li>metricsLock to lock access to the polling metrics objects.
   * </ul>
   */
  private static final class MockedGateway extends GatewayImplBase {

    private final Map<StreamActivatedJobsRequest, StreamObserver<ActivatedJob>> openStreams =
        new HashMap<>();
    private final Object responsesLock = new Object();
    private boolean isInErrorMode = false;
    private ActivateJobsResponse pollSuccessResponse = ActivateJobsResponse.newBuilder().build();
    private final Queue<ActivateJobsResponse> oneOffPollResponses = new ArrayDeque<>();
    private StatusRuntimeException pollErrorResponse = new StatusRuntimeException(Status.UNKNOWN);

    private final Object requestedJobCountsLock = new Object();
    private final List<Integer> requestedJobCounts = new ArrayList<>();

    private final Object failedJobsLock = new Object();
    private final List<FailJobRequest> failedJobs = new ArrayList<>();

    private final Object metricsLock = new Object();
    private boolean isMeasuring = false;
    private long countedPolls = 0;
    private Instant lastPoll = null;
    private Duration timeBetweenLatestPolls = null;

    @Override
    public void activateJobs(
        final ActivateJobsRequest request,
        final StreamObserver<ActivateJobsResponse> responseObserver) {
      synchronized (requestedJobCountsLock) {
        requestedJobCounts.add(request.getMaxJobsToActivate());
      }
      synchronized (metricsLock) {
        if (isMeasuring) {
          final Instant now = Instant.now();
          countedPolls++;
          if (lastPoll != null) {
            timeBetweenLatestPolls = Duration.between(lastPoll, now);
          }
          lastPoll = now;
        }
      }
      synchronized (responsesLock) {
        if (isInErrorMode) {
          responseObserver.onError(pollErrorResponse);
        } else {
          final ActivateJobsResponse oneOffResponse = oneOffPollResponses.poll();
          responseObserver.onNext(oneOffResponse != null ? oneOffResponse : pollSuccessResponse);
          responseObserver.onCompleted();
        }
      }
    }

    @Override
    public void streamActivatedJobs(
        final StreamActivatedJobsRequest request,
        final StreamObserver<ActivatedJob> responseObserver) {
      final ServerCallStreamObserver<ActivatedJob> observer =
          (ServerCallStreamObserver<ActivatedJob>) responseObserver;
      openStreams.put(request, responseObserver);
      observer.setOnCancelHandler(() -> openStreams.remove(request));
      observer.setOnCloseHandler(() -> openStreams.remove(request));
    }

    public void respondWith(final List<ActivatedJob> jobs) {
      synchronized (responsesLock) {
        System.out.println("Now responding with jobs");
        isInErrorMode = false;
        pollSuccessResponse = ActivateJobsResponse.newBuilder().addAllJobs(jobs).build();
      }
    }

    /** Answers the next poll with these jobs, ahead of the response set by respondWith. */
    public void respondOnceWith(final List<ActivatedJob> jobs) {
      synchronized (responsesLock) {
        oneOffPollResponses.add(ActivateJobsResponse.newBuilder().addAllJobs(jobs).build());
      }
    }

    public void pushJob(final ActivatedJob job) {
      openStreams.values().stream().findFirst().ifPresent((observer) -> observer.onNext(job));
    }

    public void pushJobs(final List<ActivatedJob> jobs) {
      openStreams.values().stream()
          .findFirst()
          .ifPresent((observer) -> jobs.forEach(observer::onNext));
    }

    public void respondWith(final StatusRuntimeException throwable) {
      synchronized (responsesLock) {
        System.out.println("Now responding exceptionally");
        isInErrorMode = true;
        pollErrorResponse = throwable;
      }
    }

    public void startMeasuring() {
      synchronized (metricsLock) {
        countedPolls = 0;
        lastPoll = null;
        timeBetweenLatestPolls = null;
        isMeasuring = true;
      }
    }

    public void stopMeasuring() {
      synchronized (metricsLock) {
        isMeasuring = false;
      }
    }

    public Duration getTimeBetweenLatestPolls() {
      synchronized (metricsLock) {
        return timeBetweenLatestPolls;
      }
    }

    public long getCountedPolls() {
      synchronized (metricsLock) {
        return countedPolls;
      }
    }

    public List<Integer> getRequestedJobCounts() {
      synchronized (requestedJobCountsLock) {
        return new ArrayList<>(requestedJobCounts);
      }
    }

    @Override
    public void failJob(
        final FailJobRequest request, final StreamObserver<FailJobResponse> responseObserver) {
      synchronized (failedJobsLock) {
        failedJobs.add(request);
      }
      responseObserver.onNext(FailJobResponse.newBuilder().build());
      responseObserver.onCompleted();
    }

    public List<FailJobRequest> getFailedJobs() {
      synchronized (failedJobsLock) {
        return new ArrayList<>(failedJobs);
      }
    }
  }
}
