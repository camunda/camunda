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

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.client.api.search.enums.IncidentErrorType;
import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.api.coverage.model.ImmutableDecisionCoverage;
import io.camunda.process.test.api.coverage.model.ImmutableProcessCoverage;
import io.camunda.process.test.api.testCases.instructions.ImmutableIncreaseTimeInstruction;
import io.camunda.process.test.api.testresult.ImmutableElementInstanceResult;
import io.camunda.process.test.api.testresult.ImmutableIncidentResult;
import io.camunda.process.test.api.testresult.ImmutableMessageSubscriptionResult;
import io.camunda.process.test.api.testresult.ImmutableProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ImmutableProcessTestResult;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ProcessTestResult;
import java.time.Duration;
import java.time.OffsetDateTime;
import org.junit.jupiter.api.Test;

/**
 * The reports are handed over as JSON, for example, to a UI. Every type must survive the round trip
 * with the object mapper that reads the test cases.
 */
class TestSuiteRunResultJsonTest {

  private static final ObjectMapper OBJECT_MAPPER =
      new ObjectMapper()
          .registerModules(new Jdk8Module(), new JavaTimeModule())
          .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

  private static final ObjectMapper READABLE_OBJECT_MAPPER =
      OBJECT_MAPPER
          .copy()
          .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS)
          .disable(SerializationFeature.WRITE_DURATIONS_AS_TIMESTAMPS);

  @Test
  void shouldRoundTripTestSuiteRunResult() throws Exception {
    // given
    final TestSuiteRunResult result =
        ImmutableTestSuiteRunResult.builder()
            .summary(
                ImmutableTestSuiteSummary.builder()
                    .totalCount(2)
                    .passedCount(1)
                    .failedCount(1)
                    .duration(Duration.ofMillis(9001))
                    .startDate(OffsetDateTime.parse("2026-12-18T08:00:00Z"))
                    .build())
            .addTestCaseResults(passedTestCaseFileResult())
            .addTestCaseResults(failedTestCaseFileResult())
            .coverage(coverage())
            .build();

    // when / then
    assertThat(roundTrip(OBJECT_MAPPER, result, TestSuiteRunResult.class)).isEqualTo(result);
    assertThat(roundTrip(READABLE_OBJECT_MAPPER, result, TestSuiteRunResult.class))
        .isEqualTo(result);
  }

  @Test
  void shouldRoundTripTestCaseFileSuiteResult() throws Exception {
    // given
    final TestCaseFileSuiteResult passed = passedTestCaseFileResult();
    final TestCaseFileSuiteResult failed = failedTestCaseFileResult();

    // when / then
    assertThat(roundTrip(OBJECT_MAPPER, passed, TestCaseFileSuiteResult.class)).isEqualTo(passed);
    assertThat(roundTrip(OBJECT_MAPPER, failed, TestCaseFileSuiteResult.class)).isEqualTo(failed);
  }

  @Test
  void shouldRoundTripTestCaseFileResult() throws Exception {
    // given
    final TestCaseFileResult result =
        ImmutableTestCaseFileResult.builder()
            .fileName("invoice.json")
            .name("Missing worker")
            .duration(Duration.ofMillis(5772))
            .status(TestCaseRunStatus.FAILED)
            .failure(failure())
            .build();

    // when / then
    assertThat(roundTrip(OBJECT_MAPPER, result, TestCaseFileResult.class)).isEqualTo(result);
  }

  @Test
  void shouldRoundTripTestSuiteRunResultWithoutCoverage() throws Exception {
    // given
    final TestSuiteRunResult result =
        ImmutableTestSuiteRunResult.builder()
            .summary(
                ImmutableTestSuiteSummary.builder()
                    .totalCount(0)
                    .passedCount(0)
                    .failedCount(0)
                    .duration(Duration.ZERO)
                    .startDate(OffsetDateTime.parse("2026-12-18T08:00:00Z"))
                    .build())
            .build();

    // when / then
    assertThat(result.getCoverage()).isEmpty();
    assertThat(roundTrip(OBJECT_MAPPER, result, TestSuiteRunResult.class)).isEqualTo(result);
  }

  @Test
  void shouldRoundTripTestCaseFile() throws Exception {
    // given
    final TestCaseFile testCaseFile =
        TestCaseFile.of(
            "test-cases.json",
            ImmutableTestCase.builder()
                .name("test case")
                .description("a description")
                .addInstructions(
                    ImmutableIncreaseTimeInstruction.builder()
                        .duration(Duration.ofHours(1))
                        .build())
                .build());

    // when / then
    assertThat(roundTrip(OBJECT_MAPPER, testCaseFile, TestCaseFile.class)).isEqualTo(testCaseFile);
  }

  @Test
  void shouldRoundTripProcessTestResult() throws Exception {
    // given
    final ProcessTestResult processTestResult =
        ImmutableProcessTestResult.builder()
            .addProcessInstanceTestResults(processInstanceResult())
            .build();

    // when / then
    assertThat(roundTrip(OBJECT_MAPPER, processTestResult, ProcessTestResult.class))
        .isEqualTo(processTestResult);
  }

  @Test
  void shouldWriteProcessInstanceResultAsPlainJson() throws Exception {
    // given
    final ProcessInstanceTestResult processInstance = processInstanceResult();

    // when
    final JsonNode json = OBJECT_MAPPER.valueToTree(processInstance);

    // then: no client objects, the key is a string, the variables are JSON values
    assertThat(json.get("processInstanceKey").isTextual()).isTrue();
    assertThat(json.get("state").asText()).isEqualTo("ACTIVE");
    assertThat(json.get("variables").get("approved").isBoolean()).isTrue();
    assertThat(json.get("variables").get("invoice").get("supplier").get("name").asText())
        .isEqualTo("Acme GmbH");
    assertThat(json.get("activeElementInstances").get(0).get("elementId").asText())
        .isEqualTo("archive");
  }

  private static TestCaseFileSuiteResult passedTestCaseFileResult() {
    return ImmutableTestCaseFileSuiteResult.builder()
        .fileName("invoice.json")
        .name("Happy path")
        .duration(Duration.ofMillis(1685))
        .status(TestCaseRunStatus.PASSED)
        .addProcessInstanceResults(processInstanceResult())
        .coverage(coverage())
        .build();
  }

  private static TestCaseFileSuiteResult failedTestCaseFileResult() {
    // without coverage
    return ImmutableTestCaseFileSuiteResult.builder()
        .fileName("invoice.json")
        .name("Missing worker")
        .duration(Duration.ofMillis(5772))
        .status(TestCaseRunStatus.FAILED)
        .failure(failure())
        .addProcessInstanceResults(processInstanceResult())
        .build();
  }

  private static TestCaseFailure failure() {
    return ImmutableTestCaseFailure.builder()
        .message("expected failure")
        .instruction(
            ImmutableIncreaseTimeInstruction.builder().duration(Duration.ofSeconds(30)).build())
        .instructionIndex(5)
        .build();
  }

  private static TestCoverage coverage() {
    return ImmutableTestCoverage.builder()
        .addProcessCoverages(
            ImmutableProcessCoverage.builder()
                .processDefinitionId("invoice")
                .addCompletedElements("start", "approve")
                .addTakenSequenceFlows("flow-1")
                .coverage(0.5)
                .build())
        .addDecisionCoverages(
            ImmutableDecisionCoverage.builder()
                .decisionDefinitionId("auto-approve")
                .addMatchedRuleIds("rule-1")
                .addMatchedRuleIndices(5)
                .coverage(0.2)
                .build())
        .build();
  }

  private static ProcessInstanceTestResult processInstanceResult() {
    return ImmutableProcessInstanceTestResult.builder()
        .processDefinitionId("invoice")
        .processDefinitionVersion(1)
        .processInstanceKey("2251799813685329")
        .state(ProcessInstanceState.ACTIVE)
        .putVariables("approved", true)
        .putVariables("nothing", null)
        .putVariables(
            "invoice", readJson("{\"id\":\"INV-1\",\"supplier\":{\"name\":\"Acme GmbH\"}}"))
        .addActiveElementInstances(
            ImmutableElementInstanceResult.builder()
                .elementId("archive")
                .elementName("Archive invoice")
                .build())
        // an element without a name
        .addActiveElementInstances(
            ImmutableElementInstanceResult.builder().elementId("end").build())
        .addActiveIncidents(
            ImmutableIncidentResult.builder()
                .elementId("archive")
                .errorType(IncidentErrorType.JOB_NO_RETRIES)
                .errorMessage("No retries left.")
                .build())
        .addActiveMessageSubscriptions(
            ImmutableMessageSubscriptionResult.builder()
                .elementId("wait")
                .messageName("payment")
                .correlationKey("INV-1")
                .build())
        .build();
  }

  private static Object readJson(final String json) {
    try {
      return OBJECT_MAPPER.readValue(json, Object.class);
    } catch (final Exception e) {
      throw new IllegalArgumentException(e);
    }
  }

  private static <T> T roundTrip(final ObjectMapper mapper, final T value, final Class<T> type)
      throws Exception {
    return mapper.readValue(mapper.writeValueAsString(value), type);
  }
}
