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
import io.camunda.process.test.api.coverage.model.DecisionCoverage;
import io.camunda.process.test.api.coverage.model.ProcessCoverage;
import java.util.List;
import org.immutables.value.Value;

/** The coverage of a test case or of a test suite. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestCoverage.Builder.class)
public interface TestCoverage {

  /**
   * Returns the coverage of the process definitions.
   *
   * @return the process coverages
   */
  List<ProcessCoverage> getProcessCoverages();

  /**
   * Returns the coverage of the decision definitions.
   *
   * @return the decision coverages
   */
  List<DecisionCoverage> getDecisionCoverages();
}
