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
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntime;
import io.camunda.process.test.api.runtime.CamundaProcessTestRuntimeBuilder;
import io.camunda.process.test.impl.configuration.AssertionConfiguration;
import io.camunda.process.test.impl.configuration.CamundaProcessTestRuntimeConfiguration;
import io.camunda.process.test.impl.configuration.CoverageReportConfiguration;
import io.camunda.process.test.impl.judge.JudgeConfigResolver;
import io.camunda.process.test.impl.lifecycle.CamundaProcessTestLifecycleImpl;
import io.camunda.process.test.impl.proxy.CamundaClientProxy;
import io.camunda.process.test.impl.proxy.CamundaProcessTestContextProxy;
import io.camunda.process.test.impl.proxy.TestCaseRunnerProxy;
import io.camunda.process.test.impl.runtime.CamundaProcessTestContainerRuntime;
import io.camunda.process.test.impl.runtime.CamundaSpringProcessTestRuntimeBuilder;
import io.camunda.process.test.impl.similarity.SemanticSimilarityConfigResolver;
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

  // Spring creates a listener per test class and has no scope that spans the test classes of a test
  // run. Share the collector in a static field to report the coverage of all test classes together.
  private static CoverageCollector sharedCoverageCollector;

  private final CamundaProcessTestRuntimeBuilder containerRuntimeBuilder;
  private final Consumer<String> testResultPrintStream;
  private final CoverageCollectorBuilder coverageCollectorBuilder;

  private CamundaProcessTestLifecycle lifecycle;
  private TestCaseLifecycle testCase;
  private CamundaClient client;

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
    this.testResultPrintStream = testResultPrintStream;
  }

  @Override
  public void beforeTestClass(final TestContext testContext) {
    final ApplicationContext applicationContext = testContext.getApplicationContext();
    final CamundaProcessTestRuntimeConfiguration runtimeConfiguration =
        applicationContext.getBean(CamundaProcessTestRuntimeConfiguration.class);

    final JsonMapper jsonMapper = applicationContext.getBean(JsonMapper.class);

    // create runtime
    final CamundaProcessTestRuntime runtime = buildRuntime(testContext, runtimeConfiguration);

    // create process coverage
    final CoverageReportConfiguration coverageReportConfiguration =
        runtimeConfiguration.getCoverage();
    coverageCollectorBuilder
        .reportDirectory(coverageReportConfiguration.getReportDirectory())
        .excludeProcessDefinitionIds(coverageReportConfiguration.getExcludedProcesses())
        .excludeDecisionDefinitionIds(coverageReportConfiguration.getExcludedDecisions())
        .queryPageLimit(runtimeConfiguration.getQueryPageLimit());
    final CoverageCollector coverageCollector =
        getOrCreateSharedCoverageCollector(coverageCollectorBuilder);

    // create lifecycle
    final AssertionConfiguration assertionConfiguration = runtimeConfiguration.getAssertion();
    lifecycle =
        CamundaProcessTestLifecycle.newBuilder()
            .runtime(runtime)
            .jsonMapper(jsonMapper)
            .judgeConfig(
                JudgeConfigResolver.resolve(applicationContext, runtimeConfiguration.getJudge())
                    .orElse(null))
            .semanticSimilarityConfig(
                SemanticSimilarityConfigResolver.resolve(
                        applicationContext, runtimeConfiguration.getSimilarity())
                    .orElse(null))
            .assertionTimeout(assertionConfiguration.getTimeout().orElse(null))
            .assertionInterval(assertionConfiguration.getInterval().orElse(null))
            .queryPageLimit(runtimeConfiguration.getQueryPageLimit())
            .clockResetEnabled(runtimeConfiguration.isClockResetEnabled())
            .dataDeletionMode(runtimeConfiguration.getDataDeletionMode())
            .coverageCollector(coverageCollector)
            .printStream(testResultPrintStream)
            .build();
    lifecycle.start();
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
    testCase = lifecycle.newTestCase();

    final CamundaProcessTestContext camundaProcessTestContext = lifecycle.getContext();
    client = camundaProcessTestContext.createClient();

    // fill proxies
    testContext.getApplicationContext().getBean(CamundaClientProxy.class).setDelegate(client);
    testContext
        .getApplicationContext()
        .getBean(CamundaProcessTestContextProxy.class)
        .setDelegate(camundaProcessTestContext);
    testContext
        .getApplicationContext()
        .getBean(TestCaseRunnerProxy.class)
        .setDelegate(lifecycle.createTestCaseRunner());

    // publish Zeebe client
    testContext
        .getApplicationContext()
        .publishEvent(new CamundaClientCreatedSpringEvent(this, client));

    testCase.begin(testContext.getTestClass(), testContext.getTestMethod());
  }

  @Override
  public void afterTestMethod(final TestContext testContext) throws Exception {
    final ApplicationContext applicationContext = testContext.getApplicationContext();

    if (lifecycle == null || testCase == null) {
      // Skip if the runtime is not created.
      return;
    }

    testCase.stopConditionalBehaviors();

    final java.lang.reflect.Method testMethod = testContext.getTestMethod();
    testCase.collectCoverage(
        CoverageTestIdentifier.of(
            testContext.getTestClass(), testMethod.getName(), getDisplayName(testMethod)));
    if (isTestFailed(testContext)) {
      testCase.printTestResult();
    }

    // close Zeebe clients
    applicationContext.publishEvent(new CamundaClientClosingSpringEvent(this, client));

    // reset assertions and close the created clients
    testCase.cleanup();

    // clean up proxies
    applicationContext.getBean(CamundaClientProxy.class).removeDelegate();
    applicationContext.getBean(CamundaProcessTestContextProxy.class).removeDelegate();
    applicationContext.getBean(TestCaseRunnerProxy.class).removeDelegate();

    // final steps: reset the time and delete data
    // It's important that the runtime clock is reset before the cleanup is started, as doing it
    // the other way around leads to race conditions and inconsistencies in the tests
    testCase.resetClock();
    testCase.deleteData();
  }

  @Override
  public void afterTestClass(final TestContext testContext) throws Exception {
    if (lifecycle == null) {
      // Skip if the runtime is not created.
      return;
    }

    lifecycle.reportCoverage(CoverageTestIdentifier.suiteIdOf(testContext.getTestClass()));
    lifecycle.close();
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

  /** Returns the lifecycle, for testing. */
  CamundaProcessTestLifecycleImpl lifecycleForTesting() {
    return (CamundaProcessTestLifecycleImpl) lifecycle;
  }

  /** Returns the lifecycle of the current test case, for testing. */
  TestCaseLifecycle testCaseForTesting() {
    return testCase;
  }

  @Override
  public int getOrder() {
    return Integer.MAX_VALUE;
  }
}
