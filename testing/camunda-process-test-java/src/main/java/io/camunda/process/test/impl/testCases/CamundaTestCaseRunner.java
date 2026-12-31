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

import io.camunda.client.CamundaClient;
import io.camunda.process.test.api.CamundaAssert;
import io.camunda.process.test.api.CamundaProcessTestContext;
import io.camunda.process.test.api.assertions.DecisionInstanceAssert;
import io.camunda.process.test.api.assertions.DecisionSelector;
import io.camunda.process.test.api.assertions.IncidentAssert;
import io.camunda.process.test.api.assertions.IncidentSelector;
import io.camunda.process.test.api.assertions.ProcessInstanceAssert;
import io.camunda.process.test.api.assertions.ProcessInstanceSelector;
import io.camunda.process.test.api.assertions.UserTaskAssert;
import io.camunda.process.test.api.assertions.UserTaskSelector;
import io.camunda.process.test.api.testCases.ImmutableTestCaseFailure;
import io.camunda.process.test.api.testCases.ImmutableTestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCase;
import io.camunda.process.test.api.testCases.TestCaseFailure;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseInstruction;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class CamundaTestCaseRunner implements TestCaseRunner {

  private static final Logger LOGGER = LoggerFactory.getLogger(CamundaTestCaseRunner.class);

  private final CamundaProcessTestContext context;
  private final AssertionFacade assertionFacade;
  private final TestCaseInstructionHandlerRegistry registry;

  public CamundaTestCaseRunner(final CamundaProcessTestContext context) {
    this(context, new TestCaseAssertionFacade());
  }

  public CamundaTestCaseRunner(
      final CamundaProcessTestContext context, final AssertionFacade assertionFacade) {
    this(context, assertionFacade, new TestCaseInstructionHandlerRegistry());
  }

  public CamundaTestCaseRunner(
      final CamundaProcessTestContext context,
      final AssertionFacade assertionFacade,
      final TestCaseInstructionHandlerRegistry registry) {
    this.context = context;
    this.assertionFacade = assertionFacade;
    this.registry = registry;
  }

  @Override
  public void run(final TestCase testCase) {
    final Execution execution = runInstructions(testCase);

    if (execution.cause instanceof AssertionError) {
      throw (AssertionError) execution.cause;

    } else if (execution.cause != null) {
      final TestCaseInstruction instruction =
          testCase.getInstructions().get(execution.failedInstructionIndex);
      throw new TestCaseRunException(
          String.format(
              "Failed to execute instruction '%s': %s", instruction.getType(), instruction),
          execution.cause);
    }
  }

  @Override
  public void run(final TestCaseFile testCaseFile) {
    run(testCaseFile.getTestCase());
  }

  @Override
  public TestCaseFileResult execute(final TestCaseFile testCaseFile) {
    final TestCase testCase = testCaseFile.getTestCase();
    final Execution execution = runInstructions(testCase);

    final ImmutableTestCaseFileResult.Builder result =
        ImmutableTestCaseFileResult.builder()
            .fileName(testCaseFile.getFileName())
            .name(testCase.getName())
            .duration(execution.duration)
            .status(TestCaseRunStatus.PASSED);

    if (execution.cause != null) {
      final TestCaseFailure failure =
          ImmutableTestCaseFailure.builder()
              .message(getFailureMessage(execution.cause))
              .instruction(testCase.getInstructions().get(execution.failedInstructionIndex))
              .instructionIndex(execution.failedInstructionIndex)
              .build();
      result.status(TestCaseRunStatus.FAILED).failure(failure);
    }
    return result.build();
  }

  private Execution runInstructions(final TestCase testCase) {
    LOGGER.debug("Running test case: '{}'", testCase.getName());
    final Instant start = Instant.now();
    final List<TestCaseInstruction> instructions = testCase.getInstructions();

    int failedInstructionIndex = -1;
    Throwable failure = null;

    final CamundaClient camundaClient = context.createClient();
    try {
      for (int index = 0; index < instructions.size() && failure == null; index++) {
        try {
          executeInstruction(instructions.get(index), camundaClient);

        } catch (final AssertionError | Exception e) {
          failedInstructionIndex = index;
          failure = e;
        }
      }

    } finally {
      closeQuietly(camundaClient);
    }

    final Duration duration = Duration.between(start, Instant.now());
    LOGGER.debug("Finished test case: '{}' (duration: {})", testCase.getName(), duration);
    return new Execution(duration, failedInstructionIndex, failure);
  }

  private static void closeQuietly(final CamundaClient camundaClient) {
    if (camundaClient == null) {
      return;
    }
    try {
      camundaClient.close();
    } catch (final Exception e) {
      // the result of the test case depends on its instructions, not on closing the client
      LOGGER.debug("Failed to close the client, continue.", e);
    }
  }

  private void executeInstruction(
      final TestCaseInstruction instruction, final CamundaClient camundaClient) {
    LOGGER.debug("Executing instruction: {}", instruction);

    registry.dispatch(instruction, context, camundaClient, assertionFacade);
  }

  private static String getFailureMessage(final Throwable cause) {
    return cause.getMessage() != null ? cause.getMessage() : cause.getClass().getName();
  }

  /** The outcome of running the instructions: the failed instruction if there is a cause. */
  private static final class Execution {
    private final Duration duration;
    private final int failedInstructionIndex;
    private final Throwable cause;

    private Execution(
        final Duration duration, final int failedInstructionIndex, final Throwable cause) {
      this.duration = duration;
      this.failedInstructionIndex = failedInstructionIndex;
      this.cause = cause;
    }
  }

  private static final class TestCaseAssertionFacade implements AssertionFacade {

    @Override
    public ProcessInstanceAssert assertThatProcessInstance(final ProcessInstanceSelector selector) {
      return CamundaAssert.assertThatProcessInstance(selector);
    }

    @Override
    public UserTaskAssert assertThatUserTask(final UserTaskSelector selector) {
      return CamundaAssert.assertThatUserTask(selector);
    }

    @Override
    public DecisionInstanceAssert assertThatDecision(final DecisionSelector selector) {
      return CamundaAssert.assertThatDecision(selector);
    }

    @Override
    public IncidentAssert assertThatIncident(final IncidentSelector selector) {
      return CamundaAssert.assertThatIncident(selector);
    }
  }
}
