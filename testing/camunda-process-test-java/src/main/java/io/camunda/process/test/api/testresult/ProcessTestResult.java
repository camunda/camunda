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
package io.camunda.process.test.api.testresult;

import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import java.util.List;
import org.immutables.value.Value;

/**
 * The result of a test case, to analyze it if the test case failed. It contains the process
 * instances that were created during the test case, including their current state.
 */
@Value.Immutable
@JsonDeserialize(builder = ImmutableProcessTestResult.Builder.class)
public interface ProcessTestResult {

  /** Returns the results of the process instances that were created during the test case. */
  List<ProcessInstanceTestResult> getProcessInstanceTestResults();
}
