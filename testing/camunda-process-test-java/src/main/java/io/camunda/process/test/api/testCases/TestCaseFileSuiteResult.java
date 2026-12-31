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
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import java.util.List;
import java.util.Optional;
import org.immutables.value.Value;

/**
 * The result of a {@link TestCaseFile} that was run by a {@link TestSuiteRunner}. In addition to
 * the {@link TestCaseFileResult}, it contains the process instances and the coverage of the test
 * case.
 */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestCaseFileSuiteResult.Builder.class)
public interface TestCaseFileSuiteResult extends TestCaseFileResult {

  /**
   * Returns the results of the process instances that the test case created, whether it passed or
   * failed. For a failed test case, they show what the process instances were waiting for.
   *
   * @return the process instance results
   */
  List<ProcessInstanceTestResult> getProcessInstanceResults();

  /**
   * Returns the coverage of the test case.
   *
   * @return the coverage, or empty if no coverage collector is configured
   */
  Optional<TestCoverage> getCoverage();
}
