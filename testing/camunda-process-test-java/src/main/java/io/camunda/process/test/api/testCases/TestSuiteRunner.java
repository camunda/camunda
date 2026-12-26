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
package io.camunda.process.test.api.testCases;

import java.util.List;

/**
 * Runs a suite of {@link TestCase}s, for example, all JSON test case files of a directory, and
 * returns one report. Create it with {@link
 * io.camunda.process.test.api.CamundaProcessTestLifecycle#newTestSuiteRunner()}.
 */
public interface TestSuiteRunner {

  /**
   * Runs the test cases in the given order, and returns the report with the result of each test
   * case, the summary, and the overall coverage.
   *
   * <p>A failed test case doesn't stop the suite, and a failed instruction doesn't throw. It is
   * part of the report. An error of the runtime or the lifecycle is thrown.
   *
   * <p>The runner doesn't print anything and doesn't write report files.
   *
   * @param testCases the test cases to run, with the names of their files
   * @return the report of the test suite run
   */
  TestSuiteRunResult execute(List<TestCaseFile> testCases);
}
