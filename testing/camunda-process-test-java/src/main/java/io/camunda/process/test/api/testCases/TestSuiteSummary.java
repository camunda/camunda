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
import java.time.Duration;
import java.time.OffsetDateTime;
import org.immutables.value.Value;

/** The summary of a test suite run. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestSuiteSummary.Builder.class)
public interface TestSuiteSummary {

  /**
   * Returns the number of test cases that were run.
   *
   * @return the total count
   */
  int getTotalCount();

  /**
   * Returns the number of test cases with the status {@link TestCaseRunStatus#PASSED}.
   *
   * @return the passed count
   */
  int getPassedCount();

  /**
   * Returns the number of test cases with the status {@link TestCaseRunStatus#FAILED}.
   *
   * @return the failed count
   */
  int getFailedCount();

  /**
   * Returns the time it took to run the test cases, including the setup and the tear down of each
   * test case.
   *
   * @return the duration
   */
  Duration getDuration();

  /**
   * Returns the time when the test suite run started.
   *
   * @return the start date
   */
  OffsetDateTime getStartDate();
}
