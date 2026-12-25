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
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.camunda.client.api.command.enums.TenantFilter;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.util.ClientTest;
import io.camunda.zeebe.gateway.protocol.GatewayOuterClass;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.test.appender.ListAppender;
import org.awaitility.Awaitility;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

public final class JobPollerImplTest extends ClientTest {

  private static final String JOB_POLLER_LOGGER_NAME = "io.camunda.client.job.poller";

  private Consumer<ActivatedJob> jobConsumer;
  private IntConsumer doneCallback;
  private Consumer<Throwable> errorCallback;
  private ListAppender logCapture;

  @Before
  public void setup() {
    jobConsumer = Mockito.spy(Consumer.class);
    doneCallback = Mockito.spy(IntConsumer.class);
    errorCallback = Mockito.spy(Consumer.class);

    logCapture = new ListAppender("capture-" + JOB_POLLER_LOGGER_NAME);
    logCapture.start();
    final LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
    final org.apache.logging.log4j.core.config.LoggerConfig loggerConfig =
        new org.apache.logging.log4j.core.config.LoggerConfig(
            JOB_POLLER_LOGGER_NAME, Level.ALL, true);
    loggerConfig.addAppender(logCapture, null, null);
    ctx.getConfiguration().addLogger(JOB_POLLER_LOGGER_NAME, loggerConfig);
    ctx.updateLoggers();
  }

  @After
  public void tearDown() {
    if (logCapture != null) {
      final LoggerContext ctx = (LoggerContext) LogManager.getContext(false);
      ctx.getConfiguration().removeLogger(JOB_POLLER_LOGGER_NAME);
      ctx.updateLoggers();
      logCapture.stop();
    }
  }

  @Test
  public void shouldSetRequestTimeout() {
    // given
    final Duration requestTimeout = Duration.ofHours(123);
    final JobPoller jobPoller = getJobPoller(requestTimeout);
    final Duration deadlineOffset = Duration.ofSeconds(10);

    // when
    jobPoller.poll(123, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    rule.verifyRequestTimeout(requestTimeout.plus(deadlineOffset));
  }

  @Test
  public void shouldCallbackWhenPollComplete() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job(), TestData.job());

    // when
    getJobPoller().poll(123, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              verify(jobConsumer, times(2)).accept(any(ActivatedJob.class));
              verify(doneCallback).accept(eq(2));
              verify(errorCallback, never()).accept(any(Throwable.class));
            });
  }

  @Test
  public void shouldReportTheResponseBeforeConsumingTheJobs() {
    // given a job consumer that runs the job on the calling thread, as an executor may, and takes
    // as long as the job handler does
    gatewayService.onActivateJobsRequest(TestData.job(), TestData.job());
    final List<String> events = new CopyOnWriteArrayList<>();

    // when
    getJobPoller()
        .poll(
            123,
            job -> events.add("job"),
            () -> events.add("response"),
            activated -> events.add("done"),
            error -> events.add("error"),
            () -> true);

    // then the poll is reported as answered before the first job is consumed, not after the last
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> assertThat(events).containsExactly("response", "job", "job", "done"));
  }

  @Test
  public void shouldNotReportAResponseWhenPollFailed() {
    // given
    gatewayService.onActivateJobsRequest(new StatusRuntimeException(Status.UNAVAILABLE));
    final Runnable responseCallback = Mockito.mock(Runnable.class);

    // when
    getJobPoller()
        .poll(123, jobConsumer, responseCallback, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> verify(errorCallback).accept(any(StatusRuntimeException.class)));
    verify(responseCallback, never()).run();
  }

  @Test
  public void shouldDispatchTheJobsWhenReportingTheResponseFails() {
    // given a response callback that throws
    gatewayService.onActivateJobsRequest(TestData.job());
    final Runnable responseCallback =
        () -> {
          throw new IllegalStateException("The metrics are broken");
        };

    // when
    getJobPoller()
        .poll(123, jobConsumer, responseCallback, doneCallback, errorCallback, () -> true);

    // then the jobs are not lost and the poller is released through the done callback
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              verify(jobConsumer).accept(any(ActivatedJob.class));
              verify(doneCallback).accept(eq(1));
            });
  }

  @Test
  public void shouldCallbackWhenPollFailedWithResourceExhausted() {
    shouldCallbackWhenPollFailedWithStatus(Status.RESOURCE_EXHAUSTED);
  }

  @Test
  public void shouldCallbackWhenPollFailedWithDeadlineExceeded() {
    shouldCallbackWhenPollFailedWithStatus(Status.DEADLINE_EXCEEDED);
  }

  private void shouldCallbackWhenPollFailedWithStatus(final Status status) {
    // given
    gatewayService.onActivateJobsRequest(new StatusRuntimeException(status));

    // when
    getJobPoller().poll(123, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              verify(jobConsumer, never()).accept(any(ActivatedJob.class));
              verify(doneCallback, never()).accept(any(Integer.class));
              verify(errorCallback).accept(any(StatusRuntimeException.class));

              assertThat(eventsAt(Level.WARN))
                  .as("%s should not produce a WARN", status.getCode())
                  .isEmpty();
              assertThat(eventsAt(Level.TRACE))
                  .as("%s should be logged at TRACE", status.getCode())
                  .anySatisfy(
                      e -> {
                        assertThat(e.getMessage().getFormattedMessage())
                            .contains("Failed to activate jobs");
                        assertThat(e.getThrown()).isInstanceOf(StatusRuntimeException.class);
                      });
            });
  }

  @Test
  public void shouldCallbackWithoutLoggingWhenPollFailedAfterWorkerClosed() {
    shouldCallbackWithoutLoggingWhenPollFailedAfterWorkerClosed(Status.UNAVAILABLE);
  }

  @Test
  public void shouldCallbackWithoutLoggingWhenPollTimedOutAfterWorkerClosed() {
    shouldCallbackWithoutLoggingWhenPollFailedAfterWorkerClosed(Status.DEADLINE_EXCEEDED);
  }

  private void shouldCallbackWithoutLoggingWhenPollFailedAfterWorkerClosed(final Status status) {
    // given
    gatewayService.onActivateJobsRequest(new StatusRuntimeException(status));

    // when
    getJobPoller().poll(123, jobConsumer, doneCallback, errorCallback, () -> false);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              verify(errorCallback).accept(any(StatusRuntimeException.class));
              verify(doneCallback, never()).accept(any(Integer.class));
              assertThat(logCapture.getEvents())
                  .as("%s after close should not be logged", status.getCode())
                  .noneSatisfy(
                      e ->
                          assertThat(e.getMessage().getFormattedMessage())
                              .contains("Failed to activate jobs"));
            });
  }

  @Test
  public void shouldLogWhenHandlingPollFailureThrows() {
    // given
    gatewayService.onActivateJobsRequest(new StatusRuntimeException(Status.UNAVAILABLE));
    Mockito.doThrow(new IllegalStateException("handling failed"))
        .when(errorCallback)
        .accept(any(Throwable.class));

    // when
    getJobPoller().poll(123, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () ->
                assertThat(eventsAt(Level.WARN))
                    .anySatisfy(
                        e -> {
                          assertThat(e.getMessage().getFormattedMessage())
                              .contains("Failed to handle the result of activating jobs");
                          assertThat(e.getThrown()).isInstanceOf(IllegalStateException.class);
                        }));
  }

  private List<LogEvent> eventsAt(final Level level) {
    return logCapture.getEvents().stream()
        .filter(e -> JOB_POLLER_LOGGER_NAME.equals(e.getLoggerName()))
        .filter(e -> level.equals(e.getLevel()))
        .collect(Collectors.toList());
  }

  @Test
  public void shouldUseProvidedTenantFilterWithTenantIds() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job(), TestData.job());
    final List<String> tenantIds = Arrays.asList("tenant-a", "tenant-b");
    final JobPoller poller = getJobPollerWithTenantFilter(tenantIds, TenantFilter.PROVIDED);

    // when
    poller.poll(5, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getTenantFilter())
                  .isEqualTo(GatewayOuterClass.TenantFilter.PROVIDED);
              assertThat(request.getTenantIdsList()).containsExactlyInAnyOrderElementsOf(tenantIds);
            });
  }

  @Test
  public void shouldUseAssignedTenantFilterWithoutTenantIds() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job(), TestData.job());
    final JobPoller poller =
        getJobPollerWithTenantFilter(Collections.emptyList(), TenantFilter.ASSIGNED);

    // when
    poller.poll(5, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getTenantFilter())
                  .isEqualTo(GatewayOuterClass.TenantFilter.ASSIGNED);
              assertThat(request.getTenantIdsList())
                  .describedAs(
                      "Tenant IDs should be empty when ASSIGNED filter is used as they are determined from authorized tenants")
                  .isEmpty();
            });
  }

  @Test
  public void shouldIgnoreTenantIdsWhenUsingAssignedFilter() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job());
    final List<String> tenantIds = Arrays.asList("tenant-a", "tenant-b", "tenant-c");
    final JobPoller poller = getJobPollerWithTenantFilter(tenantIds, TenantFilter.ASSIGNED);

    // when
    poller.poll(3, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getTenantFilter())
                  .isEqualTo(GatewayOuterClass.TenantFilter.ASSIGNED);
              assertThat(request.getTenantIdsList())
                  .describedAs("Provided tenant IDs should be ignored when ASSIGNED filter is used")
                  .isEmpty();
            });
  }

  @Test
  public void shouldDefaultToProvidedTenantFilterWhenNotSpecified() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job());

    // when
    getJobPoller().poll(5, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getTenantFilter())
                  .describedAs("Should default to PROVIDED when not explicitly set")
                  .isEqualTo(GatewayOuterClass.TenantFilter.PROVIDED);
            });
  }

  @Test
  public void shouldPollWithLease() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job());

    // when
    getJobPollerWithLease(true).poll(5, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getWithLease()).isTrue();
            });
  }

  @Test
  public void shouldNotPollWithLeaseByDefault() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job());

    // when
    getJobPoller().poll(5, jobConsumer, doneCallback, errorCallback, () -> true);

    // then
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              final GatewayOuterClass.ActivateJobsRequest request = gatewayService.getLastRequest();
              assertThat(request.getWithLease()).isFalse();
            });
  }

  @Test
  public void shouldConsistentlyUseTenantFilterAcrossMultiplePolls() {
    // given
    gatewayService.onActivateJobsRequest(TestData.job());
    final JobPoller poller =
        getJobPollerWithTenantFilter(Collections.emptyList(), TenantFilter.ASSIGNED);

    // when - poll first time
    poller.poll(2, jobConsumer, doneCallback, errorCallback, () -> true);
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(() -> verify(doneCallback, times(1)).accept(any(Integer.class)));

    final GatewayOuterClass.ActivateJobsRequest firstRequest = gatewayService.getLastRequest();

    // when - poll second time
    gatewayService.onActivateJobsRequest(TestData.job());
    poller.poll(2, jobConsumer, doneCallback, errorCallback, () -> true);

    // then - both requests should use the same tenant filter
    Awaitility.await()
        .atMost(Duration.ofSeconds(5))
        .untilAsserted(
            () -> {
              verify(doneCallback, times(2)).accept(any(Integer.class));
              final GatewayOuterClass.ActivateJobsRequest secondRequest =
                  gatewayService.getLastRequest();
              assertThat(firstRequest.getTenantFilter())
                  .describedAs("First poll should use ASSIGNED filter")
                  .isEqualTo(GatewayOuterClass.TenantFilter.ASSIGNED);
              assertThat(secondRequest.getTenantFilter())
                  .describedAs("Second poll should consistently use ASSIGNED filter")
                  .isEqualTo(GatewayOuterClass.TenantFilter.ASSIGNED);
            });
  }

  private JobPoller getJobPoller() {
    return getJobPoller(Duration.ofSeconds(10));
  }

  private JobPoller getJobPoller(final Duration requestTimeout) {
    return new JobPollerImpl(
        client,
        requestTimeout,
        "testJobType",
        "testWorkerName",
        Duration.ofSeconds(10),
        Collections.emptyList(),
        Collections.singletonList("test-tenant"),
        TenantFilter.PROVIDED,
        10,
        false);
  }

  private JobPoller getJobPollerWithTenantFilter(
      final List<String> tenantIds, final TenantFilter tenantFilter) {
    return new JobPollerImpl(
        client,
        Duration.ofSeconds(10),
        "testJobType",
        "testWorkerName",
        Duration.ofSeconds(10),
        Collections.emptyList(),
        tenantIds,
        tenantFilter,
        10,
        false);
  }

  private JobPoller getJobPollerWithLease(final boolean withLease) {
    return new JobPollerImpl(
        client,
        Duration.ofSeconds(10),
        "testJobType",
        "testWorkerName",
        Duration.ofSeconds(10),
        Collections.emptyList(),
        Collections.singletonList("test-tenant"),
        TenantFilter.PROVIDED,
        10,
        withLease);
  }

  private static final class TestData {
    private static GatewayOuterClass.ActivatedJob job() {
      return GatewayOuterClass.ActivatedJob.newBuilder()
          .setKey(12)
          .setType("foo")
          .setProcessInstanceKey(123)
          .setBpmnProcessId("test1")
          .setProcessDefinitionVersion(2)
          .setProcessDefinitionKey(23)
          .setElementId("foo")
          .setElementInstanceKey(23213)
          .setCustomHeaders("{\"version\": \"1\"}")
          .setWorker("worker1")
          .setRetries(34)
          .setDeadline(1231)
          .setVariables("{\"key\": \"val\"}")
          .setTenantId("test-tenant")
          .build();
    }
  }
}
