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
package io.camunda.process.test.impl.testCases;

import io.camunda.process.test.api.testCases.TestCaseFailure;
import io.camunda.process.test.api.testCases.TestCaseInstruction;

public final class TestCaseFailureImpl implements TestCaseFailure {

  private final String message;
  private final TestCaseInstruction instruction;
  private final int instructionIndex;

  public TestCaseFailureImpl(
      final String message, final TestCaseInstruction instruction, final int instructionIndex) {
    this.message = message;
    this.instruction = instruction;
    this.instructionIndex = instructionIndex;
  }

  @Override
  public String getMessage() {
    return message;
  }

  @Override
  public TestCaseInstruction getInstruction() {
    return instruction;
  }

  @Override
  public int getInstructionIndex() {
    return instructionIndex;
  }

  @Override
  public String toString() {
    return "TestCaseFailure{message="
        + message
        + ", instructionIndex="
        + instructionIndex
        + ", instruction="
        + instruction
        + '}';
  }
}
