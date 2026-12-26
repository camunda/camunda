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

import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import java.lang.reflect.Method;

/**
 * The lifecycle of one test case. Create it with {@link CamundaProcessTestLifecycle#newTestCase()}.
 *
 * <p>Call {@link #begin()} before the test, and {@link #end(CoverageTestIdentifier, boolean)} after
 * it. {@code end} runs the standard steps in the standard order. To skip or reorder a step, call
 * the steps one by one instead. For example, skip {@link #deleteData()} if the application deploys
 * its resources once on startup.
 *
 * <p>The steps after the test don't require a successful {@code begin}. They skip what depends on
 * the test case if {@code begin} failed before it was ready.
 *
 * <p>The standard order after the test is:
 *
 * <ol>
 *   <li>{@link #stopConditionalBehaviors()}
 *   <li>{@link #collectCoverage(CoverageTestIdentifier)}
 *   <li>{@link #printTestResult()}, if the test failed
 *   <li>{@link #cleanup()}
 *   <li>{@link #resetClock()}
 *   <li>{@link #deleteData()}
 * </ol>
 *
 * <p>The clock is reset before the data is deleted.
 */
public interface TestCaseLifecycle {

  /**
   * Prepares the test case: waits until the cluster is ready, reads the start time of the test case
   * from the runtime, and initializes the assertions. Resources are not deployed.
   *
   * <p>Only the data that is created after the start time is visible to the assertions of the test
   * case.
   */
  void begin();

  /**
   * Prepares the test case like {@link #begin()}, and deploys the resources of the {@link
   * TestDeployment} annotation of the test method or the test class.
   *
   * @param testClass the test class
   * @param testMethod the test method
   */
  void begin(Class<?> testClass, Method testMethod);

  /**
   * Creates a runner for JSON test cases that runs within this test case. Call {@link #begin()}
   * before the runner runs a test case.
   *
   * @return a new test case runner
   */
  TestCaseRunner newTestCaseRunner();

  /**
   * Stops the conditional behaviors of the test case, so that they don't react while the test case
   * is collected and cleaned up. Call it first after the test.
   */
  void stopConditionalBehaviors();

  /**
   * Collects the process coverage of the test case, if a coverage collector is configured and the
   * test case began. A failure is logged and doesn't throw.
   *
   * @param testRun the identifier of the test run
   */
  void collectCoverage(CoverageTestIdentifier testRun);

  /**
   * Collects the process test result of the test case: the process instances with their state, for
   * example, the active incidents. Use it to analyze a failed test case, or to share the result
   * differently than {@link #printTestResult()}. Call it before {@link #cleanup()}.
   *
   * @return the process test result
   * @throws IllegalStateException if the test case didn't begin
   */
  ProcessTestResult collectTestResult();

  /**
   * Prints the process test result, if the test case began. Use it when the test failed. A failure
   * is logged and doesn't throw.
   */
  void printTestResult();

  /**
   * Cleans up the test case: the assertions can't be used afterwards, and the clients that were
   * created through the {@link CamundaProcessTestContext} are closed.
   */
  void cleanup();

  /**
   * Resets the clock of the runtime, unless the clock reset is disabled. A failure is logged and
   * doesn't throw.
   */
  void resetClock();

  /**
   * Deletes the data of the runtime, according to the data deletion mode. A failure is logged and
   * doesn't throw.
   */
  void deleteData();

  /**
   * Runs all steps after the test in the standard order.
   *
   * @param testRun the identifier of the test run, for the process coverage
   * @param failed whether the test failed. If so, the process test result is printed.
   */
  void end(CoverageTestIdentifier testRun, boolean failed);
}
