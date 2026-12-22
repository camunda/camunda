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

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;
import java.util.Optional;
import org.immutables.value.Value;

/** The report of a test suite run: the results of the test cases, a summary, and the coverage. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestSuiteRunResult.Builder.class)
public interface TestSuiteRunResult {

  /**
   * Returns the summary of the test suite run.
   *
   * @return the summary
   */
  TestSuiteSummary getSummary();

  /**
   * Returns the results of the test cases, in the order of the test cases that were run.
   *
   * @return the test case results
   */
  List<TestCaseFileSuiteResult> getTestCaseResults();

  /**
   * Returns the overall coverage of the test cases of this run.
   *
   * @return the overall coverage, or empty if no coverage collector is configured
   */
  Optional<TestCoverage> getCoverage();
}
