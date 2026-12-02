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

import java.time.Duration;
import java.util.Optional;

/** The result of a test case run. */
public interface TestCaseRunResult {

  /**
   * Returns the test case that was run.
   *
   * @return the test case
   */
  TestCase getTestCase();

  /**
   * Returns the time it took to run the test case.
   *
   * @return the duration
   */
  Duration getDuration();

  /**
   * Returns whether the test case passed, i.e. all its instructions were executed successfully.
   *
   * @return {@code true} if the test case passed, {@code false} if an instruction failed
   */
  boolean isPassed();

  /**
   * Returns the failure of the test case.
   *
   * @return the failure, or empty if the test case passed
   */
  Optional<TestCaseFailure> getFailure();
}
