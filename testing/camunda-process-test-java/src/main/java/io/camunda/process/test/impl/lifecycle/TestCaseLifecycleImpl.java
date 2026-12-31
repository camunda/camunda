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

import io.camunda.client.CamundaClient;
import io.camunda.process.test.api.CamundaAssertAwaitBehavior;
import io.camunda.process.test.api.TestCaseLifecycle;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import io.camunda.process.test.impl.assertions.CamundaDataSource;
import io.camunda.process.test.impl.assertions.util.CamundaAssertJsonMapper;
import io.camunda.process.test.impl.assertions.util.InstantProbeAwaitBehavior;
import io.camunda.process.test.impl.testCases.CamundaTestCaseRunner;
import io.camunda.process.test.impl.testresult.CamundaProcessTestResultCollector;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class TestCaseLifecycleImpl implements TestCaseLifecycle {

  private static final Logger LOG = LoggerFactory.getLogger(TestCaseLifecycleImpl.class);
  private static final CamundaAssertAwaitBehavior INSTANT_PROBE = new InstantProbeAwaitBehavior();

  private final CamundaProcessTestLifecycleImpl lifecycle;

  private Instant startTime;
  private CamundaClient client;
  private volatile CamundaDataSource dataSource;
  private CamundaProcessTestResultCollector resultCollector;
  private Function<CamundaDataSource, CamundaProcessTestResultCollector> resultCollectorFactory;

  TestCaseLifecycleImpl(final CamundaProcessTestLifecycleImpl lifecycle) {
    this.lifecycle = lifecycle;
    resultCollectorFactory =
        dataSource ->
            new CamundaProcessTestResultCollector(
                dataSource, new CamundaAssertJsonMapper(client.getConfiguration().getJsonMapper()));
  }

  @Override
  public void begin() {
    begin(null, null);
  }

  @Override
  public void begin(final Class<?> testClass, final Method testMethod) {
    // make this the current test case, even if begin fails, so that the context doesn't read the
    // data source of a previous test case
    lifecycle.setCurrentTestCase(this);

    // wait until the cluster is ready to accept new operations, retrying until success or timeout.
    // Reading the time below needs a ready cluster.
    lifecycle.getRuntime().waitUntilClusterReady(Duration.ofSeconds(10));

    // initialize assertions
    startTime = readCurrentRuntimeTime();
    client = lifecycle.getStartedContext().createClient();
    dataSource = new CamundaDataSource(client, startTime, lifecycle.getQueryPageLimit());
    final AssertionStateAccessor assertionState = lifecycle.getAssertionState();
    assertionState.initialize(dataSource);

    // initialize result collector
    resultCollector = resultCollectorFactory.apply(dataSource);

    // deploy resources if present
    if (testClass != null && testMethod != null) {
      lifecycle.getTestDeploymentService().deployTestResources(testMethod, testClass, client);
    }

    // set up conditional behavior engine for this test
    lifecycle
        .getConditionalBehaviorEngine()
        .start(
            () -> assertionState.initialize(dataSource),
            evaluation -> assertionState.withAwaitBehaviorOverride(INSTANT_PROBE, evaluation),
            assertionState.getAwaitBehavior().getAssertionInterval());
  }

  @Override
  public TestCaseRunner newTestCaseRunner() {
    return new CamundaTestCaseRunner(lifecycle.getStartedContext());
  }

  @Override
  public void stopConditionalBehaviors() {
    lifecycle.getConditionalBehaviorEngine().stop();
  }

  @Override
  public void collectCoverage(final CoverageTestIdentifier testRun) {
    final CoverageCollector coverageCollector = lifecycle.getCoverageCollector();
    // no data source means that begin failed before the test case could start
    if (coverageCollector == null || dataSource == null) {
      return;
    }
    try {
      coverageCollector.collectTestRunCoverage(testRun, client, startTime);
    } catch (final Throwable t) {
      LOG.warn("Failed to collect test process coverage, skipping.", t);
    }
  }

  @Override
  public ProcessTestResult collectTestResult() {
    if (resultCollector == null) {
      throw new IllegalStateException(
          "Expected the test case to have begun, but it didn't. Call begin() first.");
    }
    return resultCollector.collect();
  }

  @Override
  public void printTestResult() {
    // no result collector means that begin failed before the test case could start
    if (resultCollector == null) {
      return;
    }
    try {
      lifecycle.getProcessTestResultPrinter().print(resultCollector.collectWithJsonVariables());
    } catch (final Throwable t) {
      LOG.warn("Failed to collect test results, skipping.", t);
    }
  }

  @Override
  public void cleanup() {
    lifecycle.getAssertionState().reset();
    lifecycle.closeCreatedClients();
  }

  @Override
  public void resetClock() {
    if (!lifecycle.isClockResetEnabled()) {
      LOG.info("Runtime clock reset is disabled. Skipping.");
      return;
    }
    try {
      LOG.debug("Resetting the time");
      lifecycle.getClockClient().resetTime();
      LOG.debug("Time reset");
    } catch (final Throwable t) {
      LOG.warn(
          "Failed to reset the time, skipping. Check the runtime for details. "
              + "Note that a dirty runtime may cause failures in other test cases.",
          t);
    }
  }

  @Override
  public void deleteData() {
    try {
      lifecycle
          .getCleanupStrategy()
          .cleanup(
              lifecycle.getManagementClient(),
              () -> lifecycle.getRuntime().getCamundaClientBuilderFactory().get().build(),
              startTime);

    } catch (final Throwable t) {
      LOG.warn(
          "Failed to delete the runtime data, skipping. Check the runtime for details. "
              + "Note that a dirty runtime may cause failures in other test cases.",
          t);
    }
  }

  @Override
  public void end(final CoverageTestIdentifier testRun, final boolean failed) {
    stopConditionalBehaviors();
    // no data source means that begin failed before the test case could start
    if (dataSource != null) {
      collectCoverage(testRun);
      if (failed) {
        printTestResult();
      }
    }
    cleanup();
    // final steps: reset the time and delete data
    // It's important that the runtime clock is reset before the cleanup is started, as doing it
    // the other way around leads to race conditions and inconsistencies in the tests
    resetClock();
    deleteData();
  }

  private Instant readCurrentRuntimeTime() {
    try {
      return lifecycle.getClockClient().getCurrentTime();
    } catch (final Exception e) {
      LOG.warn(
          "Failed to read the current runtime time. Test case isolation by start time will be "
              + "disabled for this test case.",
          e);
      return null;
    }
  }

  CamundaDataSource getDataSource() {
    return dataSource;
  }

  /**
   * Replaces the result collector, for testing.
   *
   * @param resultCollector the result collector
   */
  public void useResultCollector(final CamundaProcessTestResultCollector resultCollector) {
    this.resultCollector = resultCollector;
    resultCollectorFactory = dataSource -> resultCollector;
  }
}
