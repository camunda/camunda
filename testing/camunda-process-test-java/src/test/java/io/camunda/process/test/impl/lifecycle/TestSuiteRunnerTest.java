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
package io.camunda.process.test.impl.lifecycle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.client.api.search.enums.ProcessInstanceState;
import io.camunda.process.test.api.CamundaProcessTestLifecycle;
import io.camunda.process.test.api.TestCaseLifecycle;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.coverage.model.CoverageReport;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageReport;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageRunReport;
import io.camunda.process.test.api.coverage.model.ImmutableCoverageSuiteReport;
import io.camunda.process.test.api.coverage.model.ImmutableProcessCoverage;
import io.camunda.process.test.api.coverage.model.ProcessCoverage;
import io.camunda.process.test.api.testCases.ImmutableTestCase;
import io.camunda.process.test.api.testCases.ImmutableTestCaseFailure;
import io.camunda.process.test.api.testCases.ImmutableTestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCase;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseFileSuiteResult;
import io.camunda.process.test.api.testCases.TestCaseInstruction;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCaseRunner;
import io.camunda.process.test.api.testCases.TestSuiteRunResult;
import io.camunda.process.test.api.testCases.instructions.ImmutableIncreaseTimeInstruction;
import io.camunda.process.test.api.testresult.ImmutableProcessInstanceTestResult;
import io.camunda.process.test.api.testresult.ImmutableProcessTestResult;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class TestSuiteRunnerTest {

  @Mock private CamundaProcessTestLifecycle lifecycle;
  @Mock private TestCaseLifecycle testCaseLifecycle;
  @Mock private TestCaseRunner testCaseRunner;
  @Mock private CoverageCollector coverageCollector;

  /** The test runs that the coverage collector has collected for the suite. */
  private final List<ImmutableCoverageRunReport> collectedRuns = new ArrayList<>();

  /** The test runs of an earlier suite that the coverage collector has collected. */
  private final List<ImmutableCoverageRunReport> earlierRuns = new ArrayList<>();

  private String suiteId;

  private TestSuiteRunnerImpl suiteRunner;

  @BeforeEach
  void configureMocks() {
    lenient().when(lifecycle.newTestCase()).thenReturn(testCaseLifecycle);
    lenient().when(testCaseLifecycle.newTestCaseRunner()).thenReturn(testCaseRunner);
    lenient()
        .when(testCaseLifecycle.collectTestResult())
        .thenReturn(ImmutableProcessTestResult.builder().build());

    // end the test case like the lifecycle: the coverage of the test run is collected
    lenient()
        .doAnswer(
            invocation -> {
              final CoverageTestIdentifier testRun = invocation.getArgument(0);
              suiteId = testRun.getSuiteId();
              collectedRuns.add(
                  runReport(testRun.getRunName(), processCoverage(testRun.getRunName())));
              return null;
            })
        .when(testCaseLifecycle)
        .end(any(), anyBoolean());

    // the report also contains the runs of other suites
    lenient().when(coverageCollector.getAggregatedReport()).thenAnswer(i -> coverageReport());

    suiteRunner = new TestSuiteRunnerImpl(lifecycle, Optional.of(coverageCollector));
  }

  @Test
  void shouldReturnEmptyResultWithoutTestCases() {
    // when
    final TestSuiteRunResult result = suiteRunner.execute(Collections.emptyList());

    // then
    assertThat(result.getTestCaseResults()).isEmpty();
    assertThat(result.getSummary().getTotalCount()).isZero();
    assertThat(result.getSummary().getPassedCount()).isZero();
    assertThat(result.getSummary().getFailedCount()).isZero();
    assertThat(result.getSummary().getDuration()).isGreaterThanOrEqualTo(Duration.ZERO);
    assertThat(result.getCoverage()).isEmpty();
  }

  @Test
  void shouldReportSummaryAndKeepOrderOfTestCases() {
    // given
    final TestCaseFile passed1 = testCaseFile("a.json", "passed 1");
    final TestCaseFile failed = testCaseFile("b.json", "failed");
    final TestCaseFile passed2 = testCaseFile("b.json", "passed 2");

    when(testCaseRunner.execute(passed1)).thenReturn(passedResult(passed1, 1));
    when(testCaseRunner.execute(failed)).thenReturn(failedResult(failed, 2));
    when(testCaseRunner.execute(passed2)).thenReturn(passedResult(passed2, 3));

    // when
    final OffsetDateTime before = OffsetDateTime.now();
    final TestSuiteRunResult result = suiteRunner.execute(Arrays.asList(passed1, failed, passed2));

    // then
    assertThat(result.getSummary().getTotalCount()).isEqualTo(3);
    assertThat(result.getSummary().getPassedCount()).isEqualTo(2);
    assertThat(result.getSummary().getFailedCount()).isEqualTo(1);
    assertThat(result.getSummary().getStartDate()).isBetween(before, OffsetDateTime.now());
    assertThat(result.getSummary().getDuration()).isGreaterThanOrEqualTo(Duration.ZERO);

    assertThat(result.getTestCaseResults())
        .extracting(
            TestCaseFileResult::getFileName,
            TestCaseFileResult::getName,
            TestCaseFileResult::getStatus,
            TestCaseFileResult::getDuration)
        .containsExactly(
            tuple("a.json", "passed 1", TestCaseRunStatus.PASSED, Duration.ofSeconds(1)),
            tuple("b.json", "failed", TestCaseRunStatus.FAILED, Duration.ofSeconds(2)),
            tuple("b.json", "passed 2", TestCaseRunStatus.PASSED, Duration.ofSeconds(3)));
    assertThat(result.getTestCaseResults().get(1).getFailure())
        .hasValueSatisfying(failure -> assertThat(failure.getMessage()).isEqualTo("failed"));
  }

  @Test
  void shouldRunEachTestCaseInANewLifecycle() {
    // given
    final TestCaseFile first = testCaseFile("a.json", "first");
    final TestCaseFile second = testCaseFile("a.json", "second");
    when(testCaseRunner.execute(first)).thenReturn(passedResult(first, 1));
    when(testCaseRunner.execute(second)).thenReturn(passedResult(second, 1));

    // when
    suiteRunner.execute(Arrays.asList(first, second));

    // then
    verify(lifecycle, times(2)).newTestCase();
    verify(testCaseLifecycle, times(2)).begin();
    verify(testCaseLifecycle, times(2)).end(any(), eq(false));
  }

  @Test
  void shouldContinueAfterFailedTestCase() {
    // given
    final TestCaseFile failed = testCaseFile("a.json", "failed");
    final TestCaseFile passed = testCaseFile("a.json", "passed");
    when(testCaseRunner.execute(failed)).thenReturn(failedResult(failed, 1));
    when(testCaseRunner.execute(passed)).thenReturn(passedResult(passed, 1));

    // when
    suiteRunner.execute(Arrays.asList(failed, passed));

    // then
    verify(testCaseRunner).execute(passed);
  }

  @Test
  void shouldIdentifyTestRunByFileNameAndTestCaseName() {
    // given
    final TestCaseFile first = testCaseFile("a.json", "first");
    final TestCaseFile second = testCaseFile("b.json", "second");
    when(testCaseRunner.execute(first)).thenReturn(passedResult(first, 1));
    when(testCaseRunner.execute(second)).thenReturn(failedResult(second, 1));

    // when
    suiteRunner.execute(Arrays.asList(first, second));

    // then: the test runs of the suite share the suite, the run name is unique and the display
    // name is the name of the test case
    final ArgumentCaptor<CoverageTestIdentifier> testRun =
        ArgumentCaptor.forClass(CoverageTestIdentifier.class);
    verify(testCaseLifecycle, times(2)).end(testRun.capture(), eq(false));

    assertThat(testRun.getAllValues())
        .extracting(CoverageTestIdentifier::getRunName, CoverageTestIdentifier::getDisplayName)
        .containsExactly(tuple("a.json#first", "first"), tuple("b.json#second", "second"));
    assertThat(testRun.getAllValues())
        .extracting(CoverageTestIdentifier::getSuiteId)
        .containsOnly(suiteId)
        .doesNotContainNull();
  }

  @Test
  void shouldEndTestCaseAfterCollectingItsResult() {
    // given
    final TestCaseFile testCase = testCaseFile("a.json", "test");
    when(testCaseRunner.execute(testCase)).thenReturn(passedResult(testCase, 1));

    // when
    suiteRunner.execute(Collections.singletonList(testCase));

    // then: the process instances are collected before the end of the test case deletes them
    final InOrder inOrder = inOrder(testCaseLifecycle, testCaseRunner);
    inOrder.verify(testCaseLifecycle).begin();
    inOrder.verify(testCaseRunner).execute(testCase);
    inOrder.verify(testCaseLifecycle).collectTestResult();
    inOrder.verify(testCaseLifecycle).end(any(CoverageTestIdentifier.class), eq(false));
  }

  @Test
  void shouldEndTestCaseAndThrowIfTestCaseCannotBeRun() {
    // given
    final TestCaseFile testCase = testCaseFile("a.json", "test");
    final RuntimeException error = new IllegalStateException("runtime failure");
    when(testCaseRunner.execute(testCase)).thenThrow(error);

    // when / then
    assertThatThrownBy(() -> suiteRunner.execute(Collections.singletonList(testCase)))
        .isSameAs(error);

    verify(testCaseLifecycle).end(any(), eq(false));
  }

  @Test
  void shouldEndTestCaseAndNotRunItIfItCannotBegin() {
    // given
    final TestCaseFile testCase = testCaseFile("a.json", "test");
    doThrow(new IllegalStateException("cluster not ready")).when(testCaseLifecycle).begin();

    // when / then
    assertThatThrownBy(() -> suiteRunner.execute(Collections.singletonList(testCase)))
        .isInstanceOf(IllegalStateException.class);

    verify(testCaseRunner, never()).execute(any());
    verify(testCaseLifecycle).end(any(), eq(false));
  }

  @Test
  void shouldReportCoverageOfTestCasesAndOverall() {
    // given
    final TestCaseFile first = testCaseFile("a.json", "first");
    final TestCaseFile second = testCaseFile("b.json", "second");
    when(testCaseRunner.execute(first)).thenReturn(passedResult(first, 1));
    when(testCaseRunner.execute(second)).thenReturn(passedResult(second, 1));

    // when
    final TestSuiteRunResult result = suiteRunner.execute(Arrays.asList(first, second));

    // then: each test case has the coverage of its own run
    assertThat(result.getTestCaseResults())
        .extracting(TestCaseFileSuiteResult::getCoverage)
        .allSatisfy(coverage -> assertThat(coverage).isPresent())
        .extracting(coverage -> coverage.get().getProcessCoverages())
        .containsExactly(
            Collections.singletonList(processCoverage("a.json#first")),
            Collections.singletonList(processCoverage("b.json#second")));

    // and: the overall coverage is the coverage of the suite of this run
    assertThat(result.getCoverage())
        .hasValueSatisfying(
            coverage ->
                assertThat(coverage.getProcessCoverages())
                    .containsExactly(processCoverage("a.json#first", "b.json#second")));
  }

  @Test
  void shouldNotReportCoverageOfOtherSuites() {
    // given: the coverage collector has the coverage of other runs
    final TestCaseFile testCase = testCaseFile("a.json", "test");
    when(testCaseRunner.execute(testCase)).thenReturn(passedResult(testCase, 1));
    earlierRuns.add(runReport("a.json#test", processCoverage("earlier")));

    // when
    final TestSuiteRunResult result = suiteRunner.execute(Collections.singletonList(testCase));

    // then
    assertThat(result.getTestCaseResults())
        .singleElement()
        .satisfies(
            testCaseResult ->
                assertThat(testCaseResult.getCoverage())
                    .hasValueSatisfying(
                        coverage ->
                            assertThat(coverage.getProcessCoverages())
                                .containsExactly(processCoverage("a.json#test"))));
    assertThat(result.getCoverage())
        .hasValueSatisfying(
            coverage ->
                assertThat(coverage.getProcessCoverages())
                    .containsExactly(processCoverage("a.json#test")));
  }

  @Test
  void shouldNotReportCoverageIfNoCoverageCollectorIsConfigured() {
    // given
    suiteRunner = new TestSuiteRunnerImpl(lifecycle, Optional.empty());

    final TestCaseFile testCase = testCaseFile("a.json", "test");
    when(testCaseRunner.execute(testCase)).thenReturn(passedResult(testCase, 1));

    // when
    final TestSuiteRunResult result = suiteRunner.execute(Collections.singletonList(testCase));

    // then
    assertThat(result.getTestCaseResults())
        .singleElement()
        .satisfies(
            testCaseResult -> {
              assertThat(testCaseResult.getStatus()).isEqualTo(TestCaseRunStatus.PASSED);
              assertThat(testCaseResult.getCoverage()).isEmpty();
            });
    assertThat(result.getCoverage()).isEmpty();
  }

  @Test
  void shouldNotReportCoverageOfTestCaseIfItIsNotCollected() {
    // given: the coverage of the first test case could not be collected
    final TestCaseFile first = testCaseFile("a.json", "first");
    final TestCaseFile second = testCaseFile("a.json", "second");
    when(testCaseRunner.execute(first)).thenReturn(passedResult(first, 1));
    when(testCaseRunner.execute(second)).thenReturn(passedResult(second, 1));
    doAnswer(invocation -> null)
        .doAnswer(
            invocation -> {
              final CoverageTestIdentifier testRun = invocation.getArgument(0);
              suiteId = testRun.getSuiteId();
              collectedRuns.add(runReport("a.json#second", processCoverage("a.json#second")));
              return null;
            })
        .when(testCaseLifecycle)
        .end(any(), anyBoolean());

    // when
    final TestSuiteRunResult result = suiteRunner.execute(Arrays.asList(first, second));

    // then
    assertThat(result.getTestCaseResults())
        .extracting(
            TestCaseFileResult::getName, testCaseResult -> testCaseResult.getCoverage().isPresent())
        .containsExactly(tuple("first", false), tuple("second", true));
  }

  @Test
  void shouldKeepProcessInstancesOfPassedAndFailedTestCases() {
    // given
    final TestCaseFile passed = testCaseFile("a.json", "passed");
    final TestCaseFile failed = testCaseFile("a.json", "failed");
    when(testCaseRunner.execute(passed)).thenReturn(passedResult(passed, 1));
    when(testCaseRunner.execute(failed)).thenReturn(failedResult(failed, 1));
    when(testCaseLifecycle.collectTestResult())
        .thenReturn(
            ImmutableProcessTestResult.builder()
                .addProcessInstanceTestResults(
                    processInstanceResult("1", ProcessInstanceState.COMPLETED))
                .build())
        .thenReturn(
            ImmutableProcessTestResult.builder()
                .addProcessInstanceTestResults(
                    processInstanceResult("2", ProcessInstanceState.ACTIVE))
                .build());

    // when
    final TestSuiteRunResult result = suiteRunner.execute(Arrays.asList(passed, failed));

    // then
    assertThat(result.getTestCaseResults().get(0).getProcessInstanceResults())
        .extracting(
            ProcessInstanceTestResult::getProcessInstanceKey, ProcessInstanceTestResult::getState)
        .containsExactly(tuple("1", ProcessInstanceState.COMPLETED));

    assertThat(result.getTestCaseResults().get(1).getProcessInstanceResults())
        .extracting(
            ProcessInstanceTestResult::getProcessInstanceKey, ProcessInstanceTestResult::getState)
        .containsExactly(tuple("2", ProcessInstanceState.ACTIVE));
  }

  private CoverageReport coverageReport() {
    final ImmutableCoverageReport.Builder report = ImmutableCoverageReport.builder();

    // the suites of other runs, to select the suite by its id
    report.addSuites(suiteReport("earlier-suite", earlierRuns));

    if (!collectedRuns.isEmpty()) {
      report.addSuites(suiteReport(suiteId, collectedRuns));
    }
    return report.build();
  }

  private static ImmutableCoverageSuiteReport suiteReport(
      final String id, final List<ImmutableCoverageRunReport> runs) {
    final String[] runNames =
        runs.stream().map(ImmutableCoverageRunReport::getName).toArray(String[]::new);
    return ImmutableCoverageSuiteReport.builder()
        .id(id)
        .name(id)
        .addAllRuns(runs)
        .addProcessCoverages(processCoverage(runNames))
        .build();
  }

  private static TestCaseFile testCaseFile(final String fileName, final String name) {
    final TestCase testCase = ImmutableTestCase.builder().name(name).build();
    return TestCaseFile.of(fileName, testCase);
  }

  private static TestCaseFileResult passedResult(final TestCaseFile file, final long seconds) {
    return ImmutableTestCaseFileResult.builder()
        .fileName(file.getFileName())
        .name(file.getTestCase().getName())
        .duration(Duration.ofSeconds(seconds))
        .status(TestCaseRunStatus.PASSED)
        .build();
  }

  private static TestCaseFileResult failedResult(final TestCaseFile file, final long seconds) {
    final String name = file.getTestCase().getName();
    final TestCaseInstruction instruction =
        ImmutableIncreaseTimeInstruction.builder().duration(Duration.ofSeconds(1)).build();
    return ImmutableTestCaseFileResult.builder()
        .fileName(file.getFileName())
        .name(name)
        .duration(Duration.ofSeconds(seconds))
        .status(TestCaseRunStatus.FAILED)
        .failure(
            ImmutableTestCaseFailure.builder()
                .message(name)
                .instruction(instruction)
                .instructionIndex(0)
                .build())
        .build();
  }

  private static ProcessInstanceTestResult processInstanceResult(
      final String processInstanceKey, final ProcessInstanceState state) {
    return ImmutableProcessInstanceTestResult.builder()
        .processDefinitionId("process")
        .processDefinitionVersion(1)
        .processInstanceKey(processInstanceKey)
        .state(state)
        .build();
  }

  /** A coverage whose completed elements are the given names, to tell the coverages apart. */
  private static ProcessCoverage processCoverage(final String... names) {
    return ImmutableProcessCoverage.builder()
        .processDefinitionId("process")
        .addCompletedElements(names)
        .coverage(names.length / 4.0)
        .build();
  }

  private static ImmutableCoverageRunReport runReport(
      final String name, final ProcessCoverage processCoverage) {
    return ImmutableCoverageRunReport.builder()
        .name(name)
        .addProcessCoverages(processCoverage)
        .build();
  }
}
