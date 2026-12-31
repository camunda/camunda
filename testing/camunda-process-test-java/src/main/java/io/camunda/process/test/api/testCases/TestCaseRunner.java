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

import io.camunda.process.test.api.TestCaseLifecycle;

/**
 * Runs a test case represented by a {@link TestCase}. Create it with {@link
 * TestCaseLifecycle#newTestCaseRunner()}.
 */
public interface TestCaseRunner {

  /**
   * Runs the given {@link TestCase} by executing its instructions. If an assertion instruction
   * fails, the assertion error is thrown to the caller. If the test case is executed without
   * errors, it is considered successful and all assertions have passed.
   *
   * @param testCase the test case to run
   * @throws AssertionError if an assertion instruction fails
   */
  void run(TestCase testCase);

  /**
   * Runs the {@link TestCase} of the given {@link TestCaseFile} like {@link #run(TestCase)}.
   *
   * @param testCaseFile the test case to run, with the name of its file
   * @throws AssertionError if an assertion instruction fails
   */
  void run(TestCaseFile testCaseFile);

  /**
   * Runs the {@link TestCase} of the given {@link TestCaseFile} like {@link #run(TestCase)}, but
   * returns the result instead of throwing if an instruction fails.
   *
   * @param testCaseFile the test case to run, with the name of its file
   * @return the result of the test case run
   */
  TestCaseFileResult execute(TestCaseFile testCaseFile);
}
