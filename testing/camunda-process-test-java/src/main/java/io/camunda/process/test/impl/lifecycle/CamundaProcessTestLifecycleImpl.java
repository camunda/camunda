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
package io.camunda.process.test.impl.lifecycle;

import io.camunda.client.api.JsonMapper;
import io.camunda.process.test.api.CamundaAssert;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.CamundaProcessTestLifecycle;
import io.camunda.process.test.api.DataDeletionMode;
import io.camunda.process.test.api.TestCaseLifecycle;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.model.CoverageReport;
import io.camunda.process.test.api.judge.JudgeConfig;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.similarity.SemanticSimilarityConfig;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.cleanup.CleanupStrategy;
import io.camunda.process.test.impl.cleanup.DefaultCleanupStrategyFactory;
import io.camunda.process.test.impl.client.CamundaClockClient;
import io.camunda.process.test.impl.client.CamundaClockClientImpl;
import io.camunda.process.test.impl.client.CamundaManagementClient;
import io.camunda.process.test.impl.deployment.TestDeploymentService;
import io.camunda.process.test.impl.extension.CamundaProcessTestContextImpl;
import io.camunda.process.test.impl.extension.ConditionalBehaviorEngine;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRemoteRuntime;
import io.camunda.process.test.impl.testCases.CamundaTestCaseRunner;
import io.camunda.process.test.impl.testresult.CamundaProcessTestResultPrinter;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CamundaProcessTestLifecycleImpl implements CamundaProcessTestLifecycle {

  private static final Logger LOG = LoggerFactory.getLogger(CamundaProcessTestLifecycleImpl.class);

  private final CamundaProcessTestRuntime runtime;
  private final AssertionStateAccessor assertionState;
  private final JsonMapper jsonMapper;
  private final Supplier<JudgeConfig> judgeConfig;
  private final Supplier<SemanticSimilarityConfig> semanticSimilarityConfig;
  private final Duration assertionTimeout;
  private final Duration assertionInterval;
  private final int queryPageLimit;
  private final boolean clockResetEnabled;
  private final DataDeletionMode dataDeletionMode;
  private final CoverageCollector coverageCollector;
  private final CamundaProcessTestResultPrinter processTestResultPrinter;
  private final CleanupStrategy cleanupStrategy;

  private final TestDeploymentService testDeploymentService = new TestDeploymentService();
  private final ConditionalBehaviorEngine conditionalBehaviorEngine =
      new ConditionalBehaviorEngine();
  private final List<AutoCloseable> createdClients = new ArrayList<>();

  private CamundaManagementClient managementClient;
  private CamundaClockClient clockClient;
  private CamundaProcessTestContext context;
  private volatile TestCaseLifecycleImpl currentTestCase;

  CamundaProcessTestLifecycleImpl(
      final CamundaProcessTestRuntime runtime,
      final AssertionStateAccessor assertionState,
      final JsonMapper jsonMapper,
      final Supplier<JudgeConfig> judgeConfig,
      final Supplier<SemanticSimilarityConfig> semanticSimilarityConfig,
      final Duration assertionTimeout,
      final Duration assertionInterval,
      final int queryPageLimit,
      final boolean clockResetEnabled,
      final DataDeletionMode dataDeletionMode,
      final CoverageCollector coverageCollector,
      final Consumer<String> printStream) {
    this.runtime = runtime;
    this.assertionState = assertionState;
    this.jsonMapper = jsonMapper;
    this.judgeConfig = judgeConfig;
    this.semanticSimilarityConfig = semanticSimilarityConfig;
    this.assertionTimeout = assertionTimeout;
    this.assertionInterval = assertionInterval;
    this.queryPageLimit = queryPageLimit;
    this.clockResetEnabled = clockResetEnabled;
    this.dataDeletionMode = dataDeletionMode;
    this.coverageCollector = coverageCollector;
    cleanupStrategy = DefaultCleanupStrategyFactory.create(dataDeletionMode);
    processTestResultPrinter = new CamundaProcessTestResultPrinter(printStream);
  }

  @Override
  public void start() {
    // resolve before the runtime starts, so that a failure doesn't leave a started runtime
    final JudgeConfig judge = judgeConfig.get();
    final SemanticSimilarityConfig semanticSimilarity = semanticSimilarityConfig.get();

    runtime.start();

    managementClient =
        CamundaManagementClient.createClient(runtime.getCamundaMonitoringApiAddress());
    clockClient = new CamundaClockClientImpl(runtime.getCamundaClientBuilderFactory());

    context =
        new CamundaProcessTestContextImpl(
            runtime,
            createdClients::add,
            clockClient,
            assertionState::getAwaitBehavior,
            jsonMapper,
            conditionalBehaviorEngine,
            this::getCurrentDataSource);

    if (jsonMapper != null) {
      CamundaAssert.setJsonMapper(jsonMapper);
    }
    if (judge != null) {
      CamundaAssert.setJudgeConfig(judge);
    }
    if (assertionTimeout != null) {
      CamundaAssert.setAssertionTimeout(assertionTimeout);
    }
    if (assertionInterval != null) {
      CamundaAssert.setAssertionInterval(assertionInterval);
    }
    if (semanticSimilarity != null) {
      CamundaAssert.setSemanticSimilarityConfig(semanticSimilarity);
    }
  }

  @Override
  public CamundaProcessTestContext getContext() {
    ensureStarted();
    return context;
  }

  @Override
  public TestCaseLifecycle newTestCase() {
    ensureStarted();
    return new TestCaseLifecycleImpl(this);
  }

  @Override
  public TestCaseRunner createTestCaseRunner() {
    ensureStarted();
    return new CamundaTestCaseRunner(context);
  }

  @Override
  public CoverageReport getCoverageReport() {
    return requireCoverageCollector().getAggregatedReport();
  }

  @Override
  public void reportCoverage(final String suiteId) {
    final CoverageCollector collector = requireCoverageCollector();
    try {
      collector.generateReport(suiteId);
    } catch (final Throwable t) {
      LOG.warn("Failed to report process coverage, skipping.", t);
    }
  }

  private CoverageCollector requireCoverageCollector() {
    if (coverageCollector == null) {
      throw new IllegalStateException(
          "No coverage collector is configured. Set it with the 'coverageCollector' method of the "
              + "lifecycle builder.");
    }
    return coverageCollector;
  }

  @Override
  public void close() throws Exception {
    CamundaAssert.setJudgeConfig(null);
    CamundaAssert.setSemanticSimilarityConfig(null);

    conditionalBehaviorEngine.stop();
    closeCreatedClients();
    closeQuietly(clockClient, "clock client");

    runtime.close();
  }

  // ============ For the test case lifecycle and for testing =================

  /**
   * Replaces the management client, for testing.
   *
   * @param managementClient the management client
   */
  public void useManagementClient(final CamundaManagementClient managementClient) {
    this.managementClient = managementClient;
  }

  /**
   * Replaces the clock client, for testing.
   *
   * @param clockClient the clock client
   */
  public void useClockClient(final CamundaClockClient clockClient) {
    if (this.clockClient != clockClient) {
      closeQuietly(this.clockClient, "clock client");
    }
    this.clockClient = clockClient;
  }

  CamundaProcessTestRuntime getRuntime() {
    return runtime;
  }

  AssertionStateAccessor getAssertionState() {
    return assertionState;
  }

  /** Returns the maximum number of results per query of the assertions, for testing. */
  public int getQueryPageLimit() {
    return queryPageLimit;
  }

  boolean isClockResetEnabled() {
    return clockResetEnabled;
  }

  boolean isJobActivationsCancelEnabled() {
    // only the managed runtime opts in to the endpoint: a remote runtime may be shared with the job
    // workers of other applications, which would be disrupted
    return !(runtime instanceof CamundaProcessTestRemoteRuntime);
  }

  DataDeletionMode getDataDeletionMode() {
    return dataDeletionMode;
  }

  CoverageCollector getCoverageCollector() {
    return coverageCollector;
  }

  CamundaProcessTestResultPrinter getProcessTestResultPrinter() {
    return processTestResultPrinter;
  }

  CleanupStrategy getCleanupStrategy() {
    return cleanupStrategy;
  }

  TestDeploymentService getTestDeploymentService() {
    return testDeploymentService;
  }

  ConditionalBehaviorEngine getConditionalBehaviorEngine() {
    return conditionalBehaviorEngine;
  }

  CamundaManagementClient getManagementClient() {
    return managementClient;
  }

  public CamundaClockClient getClockClient() {
    return clockClient;
  }

  CamundaProcessTestContext getStartedContext() {
    return context;
  }

  void closeCreatedClients() {
    for (final AutoCloseable client : createdClients) {
      closeQuietly(client, "client");
    }
    createdClients.clear();
  }

  void setCurrentTestCase(final TestCaseLifecycleImpl testCase) {
    currentTestCase = testCase;
  }

  private CamundaDataSource getCurrentDataSource() {
    final TestCaseLifecycleImpl testCase = currentTestCase;
    return testCase == null ? null : testCase.getDataSource();
  }

  private void ensureStarted() {
    if (context == null) {
      throw new IllegalStateException(
          "The lifecycle is not started. Call 'start()' before the test cases.");
    }
  }

  private static void closeQuietly(final AutoCloseable closeable, final String name) {
    if (closeable == null) {
      return;
    }
    try {
      closeable.close();
    } catch (final Exception e) {
      LOG.debug("Failed to close {}, continue.", name, e);
    }
  }
}
