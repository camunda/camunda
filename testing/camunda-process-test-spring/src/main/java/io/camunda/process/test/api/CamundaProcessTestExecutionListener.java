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

import io.camunda.client.CamundaClient;
import io.camunda.client.api.JsonMapper;
import io.camunda.client.spring.event.CamundaClientClosingSpringEvent;
import io.camunda.client.spring.event.CamundaClientCreatedSpringEvent;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageCollectorBuilder;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.runtime.CamundaProcessTestContainerProvider;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.assertions.util.InstantProbeAwaitBehavior;
import io.camunda.process.test.impl.cleanup.CleanupStrategy;
import io.camunda.process.test.impl.client.CamundaClockClient;
import io.camunda.process.test.impl.client.CamundaClockClientImpl;
import io.camunda.process.test.impl.client.CamundaManagementClient;
import io.camunda.process.test.impl.configuration.AssertionConfiguration;
import io.camunda.process.test.impl.configuration.CamundaProcessTestRuntimeConfiguration;
import io.camunda.process.test.impl.configuration.CoverageReportConfiguration;
import io.camunda.process.test.impl.deployment.TestDeploymentService;
import io.camunda.process.test.impl.extension.CamundaProcessTestContextImpl;
import io.camunda.process.test.impl.extension.ConditionalBehaviorEngine;
import io.camunda.process.test.impl.judge.JudgeConfigResolver;
import io.camunda.process.test.impl.proxy.CamundaClientProxy;
import io.camunda.process.test.impl.proxy.CamundaProcessTestContextProxy;
import io.camunda.process.test.impl.proxy.TestCaseRunnerProxy;
import io.camunda.process.test.impl.runtime.CamundaProcessTestContainerRuntime;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRemoteRuntime;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.impl.runtime.CamundaProcessTestRuntimeBuilder;
import io.camunda.process.test.impl.runtime.CamundaSpringProcessTestRuntimeBuilder;
import io.camunda.process.test.impl.similarity.SemanticSimilarityConfigResolver;
import io.camunda.process.test.impl.testCases.CamundaTestCaseRunner;
import io.camunda.process.test.impl.testresult.CamundaProcessTestResultCollector;
import io.camunda.process.test.impl.testresult.CamundaProcessTestResultPrinter;
import io.camunda.process.test.impl.testresult.ProcessTestResult;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationContext;
import org.springframework.core.Ordered;
import org.springframework.test.context.TestContext;
import org.springframework.test.context.TestExecutionListener;

/**
 * A Spring test execution listener that provides the runtime for process tests.
 *
 * <p>The container runtime starts before any tests have run.
 *
 * <p>Before each test method:
 *
 * <ul>
 *   <li>Create a {@link CamundaClient} to inject in the test class
 *   <li>Create a {@link CamundaProcessTestContext} to inject in the test class
 *   <li>Publish a {@link CamundaClientCreatedSpringEvent}
 * </ul>
 *
 * <p>After each test method:
 *
 * <ul>
 *   <li>Publish a {@link CamundaClientClosingSpringEvent}
 *   <li>Close created {@link CamundaClient}s
 *   <li>Purge the runtime (i.e. delete all data)
 * </ul>
 *
 * <p>The container runtime is closed once all tests have run.
 */
public class CamundaProcessTestExecutionListener implements TestExecutionListener, Ordered {

  private static final Logger LOG =
      LoggerFactory.getLogger(CamundaProcessTestExecutionListener.class);
  private static final CamundaAssertAwaitBehavior INSTANT_PROBE = new InstantProbeAwaitBehavior();

  // Spring creates a listener per test class and has no scope that spans the test classes of a test
  // run. Share the collector in a static field to report the coverage of all test classes together.
  private static CoverageCollector sharedCoverageCollector;

  private final CamundaProcessTestRuntimeBuilder containerRuntimeBuilder;
  private final CamundaProcessTestResultPrinter processTestResultPrinter;
  private final CoverageCollectorBuilder coverageCollectorBuilder;
  private final TestDeploymentService testDeploymentService;
  private final List<AutoCloseable> createdClients = new ArrayList<>();

  private CoverageCollector coverageCollector;
  private CamundaProcessTestRuntime runtime;
  private CamundaProcessTestResultCollector processTestResultCollector;
  private CamundaProcessTestContext camundaProcessTestContext;
  private CamundaManagementClient camundaManagementClient;
  private CamundaClockClient camundaClockClient;
  private CamundaDataSource dataSource;
  private volatile boolean clockResetEnabled = true;
  private Instant testCaseStartTime;

  private CamundaClient client;
  private final ConditionalBehaviorEngine conditionalBehaviorEngine =
      new ConditionalBehaviorEngine();

  public CamundaProcessTestExecutionListener() {
    this(
        CamundaProcessTestContainerRuntime.newBuilder(), CoverageCollector.newBuilder(), LOG::info);
  }

  CamundaProcessTestExecutionListener(
      final CamundaProcessTestRuntimeBuilder containerRuntimeBuilder,
      final CoverageCollectorBuilder coverageCollectorBuilder,
      final Consumer<String> testResultPrintStream) {
    this.containerRuntimeBuilder = containerRuntimeBuilder;
    this.coverageCollectorBuilder = coverageCollectorBuilder.printStream(testResultPrintStream);
    processTestResultPrinter = new CamundaProcessTestResultPrinter(testResultPrintStream);
    testDeploymentService = new TestDeploymentService();
  }

  @Override
  public void beforeTestClass(final TestContext testContext) {
    final CamundaProcessTestRuntimeConfiguration runtimeConfiguration =
        testContext.getApplicationContext().getBean(CamundaProcessTestRuntimeConfiguration.class);
    clockResetEnabled = runtimeConfiguration.isClockResetEnabled();

    final JsonMapper jsonMapper = testContext.getApplicationContext().getBean(JsonMapper.class);

    // create runtime
    runtime = buildRuntime(testContext, runtimeConfiguration);
    runtime.start();

    camundaManagementClient = createManagementClient();
    camundaClockClient = new CamundaClockClientImpl(runtime.getCamundaClientBuilderFactory());

    camundaProcessTestContext =
        new CamundaProcessTestContextImpl(
            runtime,
            createdClients::add,
            camundaClockClient,
            CamundaAssert::getAwaitBehavior,
            jsonMapper,
            conditionalBehaviorEngine,
            () -> dataSource);

    // create process coverage
    final CoverageReportConfiguration coverageReportConfiguration =
        runtimeConfiguration.getCoverage();
    coverageCollectorBuilder
        .reportDirectory(coverageReportConfiguration.getReportDirectory())
        .excludeProcessDefinitionIds(coverageReportConfiguration.getExcludedProcesses())
        .excludeDecisionDefinitionIds(coverageReportConfiguration.getExcludedDecisions())
        .queryPageLimit(runtimeConfiguration.getQueryPageLimit());
    coverageCollector = getOrCreateSharedCoverageCollector(coverageCollectorBuilder);

    // initializations
    initializeJsonMapper(jsonMapper);
    initializeJudgeConfig(testContext, runtimeConfiguration);
    initializeAssertions(runtimeConfiguration.getAssertion());
    initializeSemanticSimilarityConfig(testContext, runtimeConfiguration);
  }

  private static synchronized CoverageCollector getOrCreateSharedCoverageCollector(
      final CoverageCollectorBuilder coverageCollectorBuilder) {
    if (sharedCoverageCollector == null) {
      sharedCoverageCollector = coverageCollectorBuilder.build();
    }
    return sharedCoverageCollector;
  }

  /** Forgets the shared collector, so that the next test class creates a new one. */
  static synchronized void resetSharedCoverageCollector() {
    sharedCoverageCollector = null;
  }

  @Override
  public void beforeTestMethod(final TestContext testContext) {
    // forget the previous test case, so that afterTestMethod doesn't use it if this method fails
    testCaseStartTime = null;
    dataSource = null;
    processTestResultCollector = null;

    client = createClient(camundaProcessTestContext);

    // fill proxies
    testContext.getApplicationContext().getBean(CamundaClientProxy.class).setDelegate(client);
    testContext
        .getApplicationContext()
        .getBean(CamundaProcessTestContextProxy.class)
        .setDelegate(camundaProcessTestContext);
    testContext
        .getApplicationContext()
        .getBean(TestCaseRunnerProxy.class)
        .setDelegate(new CamundaTestCaseRunner(camundaProcessTestContext));

    // publish Zeebe client
    testContext
        .getApplicationContext()
        .publishEvent(new CamundaClientCreatedSpringEvent(this, client));

    // wait until the cluster is ready to accept new operations, retrying until success or timeout.
    // Reading the time below needs a ready cluster.
    runtime.waitUntilClusterReady(Duration.ofSeconds(10));

    // initialize assertions
    testCaseStartTime = readCurrentRuntimeTime();
    final CamundaProcessTestRuntimeConfiguration runtimeConfiguration =
        testContext.getApplicationContext().getBean(CamundaProcessTestRuntimeConfiguration.class);
    final int queryPageLimit = runtimeConfiguration.getQueryPageLimit();
    dataSource = new CamundaDataSource(client, testCaseStartTime, queryPageLimit);
    CamundaAssert.initialize(dataSource);

    // initialize result collector
    processTestResultCollector = new CamundaProcessTestResultCollector(dataSource);

    // deploy resources
    testDeploymentService.deployTestResources(
        testContext.getTestMethod(), testContext.getTestClass(), client);

    // set up conditional behavior engine for this test
    conditionalBehaviorEngine.start(
        () -> CamundaAssert.initialize(dataSource),
        evaluation -> CamundaAssert.withAwaitBehaviorOverride(INSTANT_PROBE, evaluation),
        CamundaAssert.getAwaitBehavior().getAssertionInterval());
  }

  @Override
  public void afterTestMethod(final TestContext testContext) throws Exception {
    final ApplicationContext applicationContext = testContext.getApplicationContext();

    if (runtime == null) {
      // Skip if the runtime is not created.
      return;
    }

    // stop conditional behavior engine before cleanup
    conditionalBehaviorEngine.stop();

    // no data source means that beforeTestMethod failed before the test case could start
    if (dataSource != null) {
      try {
        final java.lang.reflect.Method testMethod = testContext.getTestMethod();
        final String runName = testMethod.getName();
        final String displayName = getDisplayName(testMethod);
        coverageCollector.collectTestRunCoverage(
            CoverageTestIdentifier.of(testContext.getTestClass(), runName, displayName),
            client,
            testCaseStartTime);
      } catch (final Throwable t) {
        LOG.warn("Failed to collect test process coverage, skipping.", t);
      }
      if (isTestFailed(testContext)) {
        printTestResults();
      }
    }
    // reset assertions
    CamundaAssert.reset();
    // close Zeebe clients
    applicationContext.publishEvent(new CamundaClientClosingSpringEvent(this, client));

    closeCreatedClients();
    // the gateway may not detect that the closed job workers' long-polling requests are gone.
    // Only the managed runtime opts in to the endpoint: a remote runtime may be shared with
    // workers of other applications, which would be disrupted.
    if (!(runtime instanceof CamundaProcessTestRemoteRuntime)) {
      camundaManagementClient.cancelPendingJobActivations();
    }

    // clean up proxies
    applicationContext.getBean(CamundaClientProxy.class).removeDelegate();
    applicationContext.getBean(CamundaProcessTestContextProxy.class).removeDelegate();
    applicationContext.getBean(TestCaseRunnerProxy.class).removeDelegate();

    // final steps: reset the time and delete data
    // It's important that the runtime clock is reset before the cleanup is started, as doing it
    // the other way around leads to race conditions and inconsistencies in the tests
    if (clockResetEnabled) {
      resetRuntimeClock();
    } else {
      LOG.info("Runtime clock reset is disabled. Skipping.");
    }

    deleteRuntimeData(applicationContext);
  }

  @Override
  public void afterTestClass(final TestContext testContext) throws Exception {
    if (runtime == null) {
      // Skip if the runtime is not created.
      return;
    }

    try {
      coverageCollector.generateReport(
          CoverageTestIdentifier.suiteIdOf(testContext.getTestClass()));
    } catch (final Throwable t) {
      LOG.warn("Failed to report process coverage, skipping.", t);
    }

    CamundaAssert.setJudgeConfig(null);
    CamundaAssert.setSemanticSimilarityConfig(null);

    closeQuietly(camundaClockClient, "clock client");

    runtime.close();
  }

  private void initializeJsonMapper(final JsonMapper jsonMapper) {
    if (jsonMapper != null) {
      CamundaAssert.setJsonMapper(jsonMapper);
    }
  }

  private void initializeJudgeConfig(
      final TestContext testContext,
      final CamundaProcessTestRuntimeConfiguration runtimeConfiguration) {
    JudgeConfigResolver.resolve(
            testContext.getApplicationContext(), runtimeConfiguration.getJudge())
        .ifPresent(CamundaAssert::setJudgeConfig);
  }

  private void initializeAssertions(final AssertionConfiguration assertionConfiguration) {
    assertionConfiguration.getTimeout().ifPresent(CamundaAssert::setAssertionTimeout);
    assertionConfiguration.getInterval().ifPresent(CamundaAssert::setAssertionInterval);
  }

  private void initializeSemanticSimilarityConfig(
      final TestContext testContext,
      final CamundaProcessTestRuntimeConfiguration runtimeConfiguration) {
    SemanticSimilarityConfigResolver.resolve(
            testContext.getApplicationContext(), runtimeConfiguration.getSimilarity())
        .ifPresent(CamundaAssert::setSemanticSimilarityConfig);
  }

  private CamundaManagementClient createManagementClient() {
    return CamundaManagementClient.createClient(runtime.getCamundaMonitoringApiAddress());
  }

  private void printTestResults() {
    try {
      // collect test results
      final ProcessTestResult testResult = processTestResultCollector.collect();
      // print test results
      processTestResultPrinter.print(testResult);
    } catch (final Throwable t) {
      LOG.warn("Failed to collect test results, skipping.", t);
    }
  }

  private void deleteRuntimeData(final ApplicationContext applicationContext) {
    final CleanupStrategy cleanupStrategy = applicationContext.getBean(CleanupStrategy.class);

    try {
      cleanupStrategy.cleanup(
          camundaManagementClient,
          () -> runtime.getCamundaClientBuilderFactory().get().build(),
          testCaseStartTime);

    } catch (final Throwable t) {
      LOG.warn(
          "Failed to delete the runtime data, skipping. Check the runtime for details. "
              + "Note that a dirty runtime may cause failures in other test cases.",
          t);
    }
  }

  private void resetRuntimeClock() {
    try {
      LOG.debug("Resetting the time");
      camundaClockClient.resetTime();
      LOG.debug("Time reset");
    } catch (final Throwable t) {
      LOG.warn(
          "Failed to reset the time, skipping. Check the runtime for details. "
              + "Note that a dirty runtime may cause failures in other test cases.",
          t);
    }
  }

  private Instant readCurrentRuntimeTime() {
    try {
      return camundaClockClient.getCurrentTime();
    } catch (final Exception e) {
      LOG.warn(
          "Failed to read the current runtime time. Test case isolation by start time will be "
              + "disabled for this test case.",
          e);
      return null;
    }
  }

  private void closeCreatedClients() {
    for (final AutoCloseable client : createdClients) {
      closeQuietly(client, "client");
    }
    createdClients.clear();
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

  private CamundaProcessTestRuntime buildRuntime(
      final TestContext testContext,
      final CamundaProcessTestRuntimeConfiguration runtimeConfiguration) {

    final Map<String, CamundaProcessTestContainerProvider> containerProviders =
        testContext
            .getApplicationContext()
            .getBeansOfType(CamundaProcessTestContainerProvider.class);
    containerProviders.values().forEach(containerRuntimeBuilder::withContainerProvider);

    // Load the CamundaClientBuilderFactory from the Spring context.
    // This factory applies all camunda.client.* properties (including auth) to the client builder.
    // It is created in CamundaProcessTestDefaultConfiguration unless overridden by a custom bean.
    final CamundaClientBuilderFactory clientBuilderFactory =
        testContext.getApplicationContext().getBean(CamundaClientBuilderFactory.class);
    containerRuntimeBuilder.withCamundaClientBuilderFactory(clientBuilderFactory);

    return CamundaSpringProcessTestRuntimeBuilder.buildRuntime(
        containerRuntimeBuilder, runtimeConfiguration);
  }

  private static CamundaClient createClient(
      final CamundaProcessTestContext camundaProcessTestContext) {
    return camundaProcessTestContext.createClient();
  }

  private static boolean isTestFailed(final TestContext testContext) {
    return testContext.getTestException() != null;
  }

  /**
   * Returns the {@code @DisplayName} annotation value for the test method, or {@code null} if no
   * explicit display name is set.
   */
  private static String getDisplayName(final java.lang.reflect.Method testMethod) {
    final DisplayName annotation = testMethod.getAnnotation(DisplayName.class);
    return annotation != null ? annotation.value() : null;
  }

  @Override
  public int getOrder() {
    return Integer.MAX_VALUE;
  }
}
