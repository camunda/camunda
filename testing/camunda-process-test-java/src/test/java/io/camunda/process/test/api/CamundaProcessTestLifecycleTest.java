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
package io.camunda.process.test.api;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.CamundaClient;
import io.camunda.client.CamundaClientBuilder;
import io.camunda.client.api.ProblemDetail;
import io.camunda.client.api.command.ProblemException;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.coverage.model.CoverageReport;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.impl.client.CamundaClockClient;
import io.camunda.process.test.impl.client.CamundaManagementClient;
import io.camunda.process.test.impl.lifecycle.CamundaProcessTestLifecycleBuilderImpl;
import io.camunda.process.test.impl.lifecycle.CamundaProcessTestLifecycleImpl;
import io.camunda.process.test.impl.lifecycle.TestCaseLifecycleImpl;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRemoteRuntime;
import io.camunda.process.test.impl.testresult.CamundaProcessTestResultCollector;
import io.camunda.process.test.impl.testresult.ProcessTestResult;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Consumer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Answers;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class CamundaProcessTestLifecycleTest {

  private static final URI GRPC_API_ADDRESS = URI.create("http://my-host:100");
  private static final URI REST_API_ADDRESS = URI.create("http://my-host:200");
  private static final URI MONITORING_API_ADDRESS = URI.create("http://my-host:300");
  private static final Instant START_TIME = Instant.parse("2026-01-01T10:00:00Z");

  private static final CoverageTestIdentifier TEST_RUN =
      CoverageTestIdentifier.of("suite", "Suite", "run", null);

  @Mock private CamundaProcessTestRuntime runtime;
  @Mock private CamundaClockClient clockClient;
  @Mock private CamundaManagementClient managementClient;
  @Mock private CoverageCollector coverageCollector;
  @Mock private CamundaProcessTestResultCollector resultCollector;
  @Mock private JudgeConfig judgeConfig;
  @Mock private JudgeConfig existingJudgeConfig;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  private CamundaClientBuilder clientBuilder;

  @Mock(answer = Answers.RETURNS_DEEP_STUBS)
  private CamundaClient camundaClient;

  @BeforeEach
  void configureMocks() {
    lenient().when(runtime.getCamundaGrpcApiAddress()).thenReturn(GRPC_API_ADDRESS);
    lenient().when(runtime.getCamundaRestApiAddress()).thenReturn(REST_API_ADDRESS);
    lenient().when(runtime.getCamundaMonitoringApiAddress()).thenReturn(MONITORING_API_ADDRESS);
    lenient().when(runtime.getCamundaClientBuilderFactory()).thenReturn(() -> clientBuilder);
    lenient().when(clientBuilder.build()).thenReturn(camundaClient);
    lenient().when(clockClient.getCurrentTime()).thenReturn(START_TIME);
  }

  @AfterEach
  void resetAssertionConfig() {
    CamundaAssert.setJudgeConfig(null);
    CamundaAssert.setAssertionTimeout(CamundaAssert.DEFAULT_ASSERTION_TIMEOUT);
    CamundaAssert.setAssertionInterval(CamundaAssert.DEFAULT_ASSERTION_INTERVAL);
  }

  @Test
  void shouldRequireRuntime() {
    assertThatThrownBy(() -> CamundaProcessTestLifecycle.newBuilder().build())
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("runtime");
  }

  @Test
  void shouldRejectUsageBeforeStart() {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();

    // then
    assertThatThrownBy(lifecycle::getContext).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(lifecycle::createTestCaseRunner).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(lifecycle::newTestCase).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void shouldStartAndCloseRuntime() throws Exception {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();

    // when
    lifecycle.start();
    lifecycle.close();

    // then
    final InOrder inOrder = inOrder(runtime);
    inOrder.verify(runtime).start();
    inOrder.verify(runtime).close();
  }

  @Test
  void shouldProvideContext() {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();

    // when
    lifecycle.start();

    // then
    assertThat(lifecycle.getContext().getCamundaRestAddress()).isEqualTo(REST_API_ADDRESS);
    assertThat(lifecycle.getContext().getCamundaGrpcAddress()).isEqualTo(GRPC_API_ADDRESS);
  }

  @Test
  void shouldCreateTestCaseRunner() {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();
    lifecycle.start();

    // when
    final Object firstRunner = lifecycle.createTestCaseRunner();
    final Object secondRunner = lifecycle.createTestCaseRunner();

    // then
    assertThat(firstRunner).isNotNull().isNotSameAs(secondRunner);
  }

  @Test
  void shouldRunStepsAfterTestInStandardOrder() {
    // given
    when(camundaClient.newCompleteCommand(anyLong()).useRest().send().join())
        .thenThrow(new ProblemException(404, "reason", new ProblemDetail()));

    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(DataDeletionMode.CLUSTER_PURGE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // when
    testCase.end(TEST_RUN, false);

    // then: the clock is reset before the data is deleted
    final InOrder inOrder = inOrder(coverageCollector, clockClient, managementClient);
    inOrder.verify(coverageCollector).collectTestRunCoverage(eq(TEST_RUN), any(), eq(START_TIME));
    inOrder.verify(clockClient).resetTime();
    inOrder.verify(managementClient).purgeCluster();
  }

  @Test
  void shouldPrintTestResultOnlyIfTestFailed() {
    // given
    final StringBuilder output = new StringBuilder();
    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(DataDeletionMode.NONE, output::append);
    when(resultCollector.collect()).thenReturn(new ProcessTestResult());

    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();
    ((TestCaseLifecycleImpl) testCase).useResultCollector(resultCollector);

    // when
    testCase.end(TEST_RUN, false);

    // then
    verify(resultCollector, never()).collect();

    // when
    final TestCaseLifecycle failedTestCase = lifecycle.newTestCase();
    failedTestCase.begin();
    ((TestCaseLifecycleImpl) failedTestCase).useResultCollector(resultCollector);
    failedTestCase.end(TEST_RUN, true);

    // then
    verify(resultCollector).collect();
    assertThat(output.toString()).startsWith("Process test results");
  }

  @Test
  void shouldRunStepsOnItsOwn() {
    // given: an integration that keeps the data, because the application deploys its resources once
    // on startup
    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(DataDeletionMode.CLUSTER_PURGE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // when
    testCase.collectCoverage(TEST_RUN);
    testCase.cleanup();
    testCase.resetClock();

    // then
    verify(coverageCollector).collectTestRunCoverage(eq(TEST_RUN), any(), eq(START_TIME));
    verify(clockClient).resetTime();
    verify(managementClient, never()).purgeCluster();
  }

  @Test
  void shouldNotCollectCoverageIfTestCaseDidNotBegin() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.newTestCase().collectCoverage(TEST_RUN);

    // then
    verify(coverageCollector, never()).collectTestRunCoverage(any(), any(), any());
  }

  @Test
  void shouldSkipClockResetIfDisabled() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(runtime, DataDeletionMode.NONE, s -> {}, false);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // when
    testCase.end(TEST_RUN, false);

    // then
    verify(clockClient, never()).resetTime();
  }

  @Test
  void shouldNotDeleteDataWithDataDeletionModeNone() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // when
    testCase.deleteData();

    // then
    verify(managementClient, never()).purgeCluster();
  }

  @Test
  void shouldCancelPendingJobActivationsOfClosedClients() {
    // given: without deleting the data, a stale job worker request could take the next test's job
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();
    final CamundaClient createdClient = mock(CamundaClient.class);
    when(clientBuilder.build()).thenReturn(createdClient);
    lifecycle.getContext().createClient();

    // when
    testCase.end(TEST_RUN, false);

    // then
    final InOrder inOrder = inOrder(createdClient, managementClient, clockClient);
    inOrder.verify(createdClient).close();
    inOrder.verify(managementClient).cancelPendingJobActivations();
    inOrder.verify(clockClient).resetTime();
  }

  @Test
  void shouldContinueCleanupIfCancellingPendingJobActivationsFails() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();
    doThrow(new RuntimeException("expected")).when(managementClient).cancelPendingJobActivations();

    // when
    testCase.end(TEST_RUN, false);

    // then
    verify(clockClient).resetTime();
  }

  @Test
  void shouldNotCancelPendingJobActivationsForRemoteRuntime() {
    // given: a remote runtime may be shared with the job workers of other applications
    final CamundaProcessTestRemoteRuntime remoteRuntime =
        mock(CamundaProcessTestRemoteRuntime.class);
    when(remoteRuntime.getCamundaClientBuilderFactory()).thenReturn(() -> clientBuilder);
    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(remoteRuntime, DataDeletionMode.NONE, s -> {}, true);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    testCase.begin();

    // when
    testCase.end(TEST_RUN, false);

    // then
    verify(managementClient, never()).cancelPendingJobActivations();
  }

  @Test
  void shouldWaitForClusterToBeReadyOnBegin() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.newTestCase().begin();

    // then
    verify(runtime).waitUntilClusterReady(Duration.ofSeconds(10));
  }

  @Test
  void shouldReadCurrentTimeOnceClusterIsReady() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.newTestCase().begin();

    // then
    final InOrder inOrder = inOrder(runtime, clockClient);
    inOrder.verify(runtime).waitUntilClusterReady(any());
    inOrder.verify(clockClient).getCurrentTime();
  }

  @Test
  void shouldFailToBeginIfClusterIsNotReady() {
    // given
    when(runtime.waitUntilClusterReady(any())).thenThrow(new RuntimeException("not ready"));
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when / then
    assertThatThrownBy(() -> lifecycle.newTestCase().begin()).hasMessage("not ready");
    verify(clockClient, never()).getCurrentTime();
  }

  @Test
  void shouldBeginIfCurrentTimeCannotBeRead() {
    // given
    when(clockClient.getCurrentTime()).thenThrow(new RuntimeException("expected"));
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();

    // when
    testCase.begin();
    testCase.collectCoverage(TEST_RUN);

    // then: the test case is not isolated by start time
    verify(coverageCollector).collectTestRunCoverage(eq(TEST_RUN), any(), isNull());
  }

  @Test
  void shouldRunCleanupStepsIfBeginFailed() {
    // given
    when(runtime.waitUntilClusterReady(any())).thenThrow(new RuntimeException("not ready"));
    final StringBuilder output = new StringBuilder();
    final CamundaProcessTestLifecycleImpl lifecycle =
        startLifecycle(DataDeletionMode.NONE, output::append);
    final TestCaseLifecycle testCase = lifecycle.newTestCase();
    assertThatThrownBy(testCase::begin).isInstanceOf(RuntimeException.class);

    // when
    testCase.end(TEST_RUN, true);

    // then: the steps that need a started test case are skipped, the others run
    verify(coverageCollector, never()).collectTestRunCoverage(any(), any(), any());
    assertThat(output.toString()).isEmpty();
    verify(clockClient).resetTime();
  }

  @Test
  void shouldCloseClockClientOnClose() throws Exception {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.close();

    // then
    verify(clockClient).close();
    verify(runtime).close();
  }

  @Test
  void shouldCloseRuntimeIfClosingClockClientFails() throws Exception {
    // given
    doThrow(new RuntimeException("expected")).when(clockClient).close();
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.close();

    // then
    verify(runtime).close();
  }

  @Test
  void shouldCloseCreatedClientsOnClose() throws Exception {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    lifecycle.getContext().createClient();
    clearInvocations(camundaClient);

    // when
    lifecycle.close();

    // then
    verify(camundaClient).close();
  }

  @Test
  void shouldCloseReplacedClockClient() throws Exception {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.useClockClient(mock(CamundaClockClient.class));

    // then
    verify(clockClient).close();
  }

  @Test
  void shouldStopConditionalBehaviorsWithoutBegin() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when / then
    lifecycle.newTestCase().stopConditionalBehaviors();
  }

  @Test
  void shouldSetJudgeOnStartAndResetItOnClose() throws Exception {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).judgeConfig(judgeConfig).build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isSameAs(judgeConfig);

    // when
    lifecycle.close();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isNull();
  }

  @Test
  void shouldSetAssertionTimeoutAndIntervalOnStart() {
    // given
    final Duration timeout = Duration.ofMinutes(5);
    final Duration interval = Duration.ofMillis(123);
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(runtime)
            .assertionTimeout(timeout)
            .assertionInterval(interval)
            .build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getAwaitBehavior().getAssertionTimeout()).isEqualTo(timeout);
    assertThat(CamundaAssert.getAwaitBehavior().getAssertionInterval()).isEqualTo(interval);
  }

  @Test
  void shouldNotChangeAssertionTimeoutAndIntervalIfNotConfigured() {
    // given
    final Duration timeout = Duration.ofMinutes(1);
    final Duration interval = Duration.ofMillis(50);
    CamundaAssert.setAssertionTimeout(timeout);
    CamundaAssert.setAssertionInterval(interval);

    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(runtime)
            .assertionTimeout(null)
            .assertionInterval(null)
            .build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getAwaitBehavior().getAssertionTimeout()).isEqualTo(timeout);
    assertThat(CamundaAssert.getAwaitBehavior().getAssertionInterval()).isEqualTo(interval);
  }

  @Test
  void shouldResolveJudgeFromPropertiesByDefault() {
    // given: the FakeChatModelAdapterProvider is registered in the service loader file and
    // configured in the properties
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isNotNull();
  }

  @Test
  void shouldKeepExistingJudgeIfNoJudgeIsConfigured() {
    // given
    CamundaAssert.setJudgeConfig(existingJudgeConfig);
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isSameAs(existingJudgeConfig);
  }

  @Test
  void shouldReplaceExistingJudgeWithConfiguredJudge() {
    // given
    CamundaAssert.setJudgeConfig(existingJudgeConfig);
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).judgeConfig(judgeConfig).build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isSameAs(judgeConfig);
  }

  @Test
  void shouldNotSetJudgeIfJudgeIsConfiguredAsNull() {
    // given: the properties configure a judge, but the caller opts out
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).judgeConfig(null).build();

    // when
    lifecycle.start();

    // then
    assertThat(CamundaAssert.getJudgeConfig()).isNull();
  }

  @Test
  void shouldReturnCoverageReport() {
    // given
    final CoverageReport report = mock(CoverageReport.class);
    when(coverageCollector.getAggregatedReport()).thenReturn(report);
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // then
    assertThat(lifecycle.getCoverageReport()).isSameAs(report);
  }

  @Test
  void shouldFailToReturnCoverageReportWithoutCoverageCollector() {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();
    lifecycle.start();

    // then
    assertThatThrownBy(lifecycle::getCoverageReport)
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("coverage collector");
  }

  @Test
  void shouldFailToReportCoverageWithoutCoverageCollector() {
    // given
    final CamundaProcessTestLifecycle lifecycle =
        CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();
    lifecycle.start();

    // then
    assertThatThrownBy(() -> lifecycle.reportCoverage("suite"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("coverage collector");
  }

  @Test
  void shouldReportCoverageOfSuite() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);

    // when
    lifecycle.reportCoverage("suite");

    // then
    verify(coverageCollector).generateReport("suite");
  }

  @Test
  void shouldIgnoreFailureOfCoverageReport() {
    // given
    final CamundaProcessTestLifecycleImpl lifecycle = startLifecycle(DataDeletionMode.NONE);
    when(coverageCollector.generateReport("suite")).thenThrow(new RuntimeException("expected"));

    // when
    lifecycle.reportCoverage("suite");

    // then
    verify(coverageCollector).generateReport("suite");
  }

  private CamundaProcessTestLifecycleImpl startLifecycle(final DataDeletionMode deletionMode) {
    return startLifecycle(deletionMode, s -> {});
  }

  private CamundaProcessTestLifecycleImpl startLifecycle(
      final DataDeletionMode deletionMode, final Consumer<String> printStream) {
    return startLifecycle(runtime, deletionMode, printStream, true);
  }

  private CamundaProcessTestLifecycleImpl startLifecycle(
      final CamundaProcessTestRuntime testRuntime,
      final DataDeletionMode deletionMode,
      final Consumer<String> printStream,
      final boolean clockResetEnabled) {
    final CamundaProcessTestLifecycleImpl lifecycle =
        new CamundaProcessTestLifecycleBuilderImpl(new CamundaAssertStateAccessor())
            .runtime(testRuntime)
            .dataDeletionMode(deletionMode)
            .clockResetEnabled(clockResetEnabled)
            .coverageCollector(coverageCollector)
            .printStream(printStream)
            .build();
    lifecycle.start();
    lifecycle.useManagementClient(managementClient);
    lifecycle.useClockClient(clockClient);
    return lifecycle;
  }
}
