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
import org.immutables.value.Value;

/** The failure of a test case: the instruction that failed and why. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestCaseFailure.Builder.class)
public interface TestCaseFailure {

  /**
   * Returns the message of the failure.
   *
   * @return the failure message
   */
  String getMessage();

  /**
   * Returns the instruction that failed.
   *
   * @return the failed instruction
   */
  TestCaseInstruction getInstruction();

  /**
   * Returns the index of the failed instruction in the instructions of the test case, starting at
   * 0.
   *
   * @return the index of the failed instruction
   */
  int getInstructionIndex();
}
