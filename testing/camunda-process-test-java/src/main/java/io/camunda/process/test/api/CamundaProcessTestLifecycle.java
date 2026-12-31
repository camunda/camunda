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
import io.camunda.process.test.api.coverage.model.CoverageReport;
import io.camunda.process.test.api.testCases.TestSuiteRunner;
import io.camunda.process.test.impl.lifecycle.CamundaProcessTestLifecycleBuilderImpl;

/**
 * The lifecycle of Camunda Process Test, independent of a test framework. The JUnit extension and
 * the Spring test listener run on it. Use it to integrate Camunda Process Test into another test
 * framework, or to run process tests outside a test framework.
 *
 * <p>The usual flow:
 *
 * <pre>
 * CamundaProcessTestLifecycle lifecycle =
 *     CamundaProcessTestLifecycle.newBuilder().runtime(runtime).build();
 *
 * lifecycle.start();                                    // before all tests
 *
 * TestCaseLifecycle testCase = lifecycle.newTestCase();
 * testCase.begin();                                     // before each test
 * // ... run the test, use lifecycle.getContext() and the CamundaAssert assertions
 * testCase.end(testRun, failed);                        // after each test
 *
 * lifecycle.reportCoverage(suiteId);                    // after all tests
 * lifecycle.close();
 * </pre>
 *
 * <p>The lifecycle owns the runtime that is passed to the builder: {@link #start()} starts it and
 * {@link #close()} closes it.
 *
 * <p>The assertions are static. Only one lifecycle at a time can run test cases in a JVM, and a
 * test case must run on the thread that calls the assertions.
 */
public interface CamundaProcessTestLifecycle extends AutoCloseable {

  /**
   * Creates a builder to configure and build the lifecycle.
   *
   * @return a new builder
   */
  static CamundaProcessTestLifecycleBuilder newBuilder() {
    return new CamundaProcessTestLifecycleBuilderImpl(new CamundaAssertStateAccessor());
  }

  /**
   * Starts the runtime and applies the configuration of the builder. Call it once before the first
   * test case.
   */
  void start();

  /**
   * Returns the context that gives the test access to the runtime, for example, to create a client,
   * control the clock, or mock job workers.
   *
   * @return the context
   * @throws IllegalStateException if the lifecycle is not started
   */
  CamundaProcessTestContext getContext();

  /**
   * Creates a runner for a suite of JSON test cases that returns one report with the results of the
   * test cases. The runner manages the {@link #newTestCase() lifecycle} of each test case itself.
   *
   * @return a new test suite runner
   * @throws IllegalStateException if the lifecycle is not started
   */
  TestSuiteRunner newTestSuiteRunner();

  /**
   * Creates the lifecycle of a new test case. It does nothing until {@link
   * TestCaseLifecycle#begin() begin} is called.
   *
   * @return the lifecycle of the test case
   * @throws IllegalStateException if the lifecycle is not started
   */
  TestCaseLifecycle newTestCase();

  /**
   * Returns the coverage report of all test runs that are collected so far. It doesn't print a
   * summary or write report files, see {@link #reportCoverage(String)}.
   *
   * @return the coverage report
   * @throws IllegalStateException if no coverage collector is configured
   */
  CoverageReport getCoverageReport();

  /**
   * Prints the coverage summary of the suite and writes the coverage report files. A failure to
   * generate the report is logged and doesn't throw.
   *
   * @param suiteId the ID of the suite, as in the {@link CoverageTestIdentifier}
   * @throws IllegalStateException if no coverage collector is configured
   */
  void reportCoverage(String suiteId);

  /**
   * Closes the runtime and releases the resources of the lifecycle. Call it once after the last
   * test case.
   *
   * @throws Exception if the runtime fails to close
   */
  @Override
  void close() throws Exception;
}
