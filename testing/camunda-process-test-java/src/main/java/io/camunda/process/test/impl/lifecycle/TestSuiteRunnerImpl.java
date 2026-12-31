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

import io.camunda.process.test.api.CamundaProcessTestLifecycle;
import io.camunda.process.test.api.TestCaseLifecycle;
import io.camunda.process.test.api.coverage.CoverageCollector;
import io.camunda.process.test.api.coverage.CoverageTestIdentifier;
import io.camunda.process.test.api.coverage.model.CoverageRunReport;
import io.camunda.process.test.api.coverage.model.CoverageSuiteReport;
import io.camunda.process.test.api.testCases.ImmutableTestCaseFileSuiteResult;
import io.camunda.process.test.api.testCases.ImmutableTestCoverage;
import io.camunda.process.test.api.testCases.ImmutableTestSuiteRunResult;
import io.camunda.process.test.api.testCases.ImmutableTestSuiteSummary;
import io.camunda.process.test.api.testCases.TestCaseFile;
import io.camunda.process.test.api.testCases.TestCaseFileResult;
import io.camunda.process.test.api.testCases.TestCaseFileSuiteResult;
import io.camunda.process.test.api.testCases.TestCaseRunStatus;
import io.camunda.process.test.api.testCases.TestCoverage;
import io.camunda.process.test.api.testCases.TestSuiteRunResult;
import io.camunda.process.test.api.testCases.TestSuiteRunner;
import io.camunda.process.test.api.testresult.ProcessInstanceTestResult;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * Runs the test cases of a suite one after another, each in its own {@link TestCaseLifecycle}. The
 * coverage is collected by the coverage collector, if there is one. The runner finds the coverage
 * of the test cases in its report by the ID of the suite, and by the name of the test run.
 */
final class TestSuiteRunnerImpl implements TestSuiteRunner {

  private static final String SUITE_NAME = "Test suite";

  private final CamundaProcessTestLifecycle lifecycle;
  private final Optional<CoverageCollector> coverageCollector;

  TestSuiteRunnerImpl(
      final CamundaProcessTestLifecycle lifecycle,
      final Optional<CoverageCollector> coverageCollector) {
    this.lifecycle = lifecycle;
    this.coverageCollector = coverageCollector;
  }

  @Override
  public TestSuiteRunResult execute(final List<TestCaseFile> testCases) {
    final OffsetDateTime startDate = OffsetDateTime.now();
    final long startNanos = System.nanoTime();
    final String suiteId = UUID.randomUUID().toString();

    final List<TestCaseFileSuiteResult> results = new ArrayList<>();
    for (final TestCaseFile testCaseFile : testCases) {
      results.add(runTestCase(testCaseFile, suiteId));
    }

    final Duration duration = Duration.ofNanos(System.nanoTime() - startNanos);

    final Optional<CoverageSuiteReport> suiteReport = readSuiteReport(suiteId);

    return ImmutableTestSuiteRunResult.builder()
        .summary(createSummary(results, startDate, duration))
        .testCaseResults(
            results.stream()
                .map(result -> addCoverage(result, suiteReport))
                .collect(Collectors.toList()))
        .coverage(suiteReport.map(TestSuiteRunnerImpl::toTestCoverage))
        .build();
  }

  private TestCaseFileSuiteResult runTestCase(
      final TestCaseFile testCaseFile, final String suiteId) {
    final String testCaseName = testCaseFile.getTestCase().getName();
    final CoverageTestIdentifier testRun =
        CoverageTestIdentifier.of(
            suiteId,
            SUITE_NAME,
            getRunName(testCaseFile.getFileName(), testCaseName),
            testCaseName);

    final TestCaseLifecycle testCaseLifecycle = lifecycle.newTestCase();
    try {
      testCaseLifecycle.begin();

      final TestCaseFileResult result = testCaseLifecycle.newTestCaseRunner().execute(testCaseFile);

      // the process instances are read before the end of the test case deletes them
      final List<ProcessInstanceTestResult> processInstanceResults =
          testCaseLifecycle.collectTestResult().getProcessInstanceTestResults();

      return ImmutableTestCaseFileSuiteResult.builder()
          .from(result)
          .processInstanceResults(processInstanceResults)
          .build();

    } finally {
      // the result is part of the report, it is not printed
      testCaseLifecycle.end(testRun, false);
    }
  }

  private Optional<CoverageSuiteReport> readSuiteReport(final String suiteId) {
    return coverageCollector.flatMap(
        collector ->
            collector.getAggregatedReport().getSuites().stream()
                .filter(suite -> suite.getId().equals(suiteId))
                .findFirst());
  }

  private static TestCaseFileSuiteResult addCoverage(
      final TestCaseFileSuiteResult result, final Optional<CoverageSuiteReport> suiteReport) {
    final String runName = getRunName(result.getFileName(), result.getName());
    final Optional<TestCoverage> coverage =
        suiteReport.flatMap(
            suite ->
                suite.getRuns().stream()
                    .filter(run -> run.getName().equals(runName))
                    .findFirst()
                    .map(TestSuiteRunnerImpl::toTestCoverage));
    return ImmutableTestCaseFileSuiteResult.copyOf(result).withCoverage(coverage);
  }

  private static String getRunName(final String fileName, final String testCaseName) {
    return fileName + "#" + testCaseName;
  }

  private static ImmutableTestSuiteSummary createSummary(
      final List<TestCaseFileSuiteResult> results,
      final OffsetDateTime startDate,
      final Duration duration) {
    final int passedCount = countByStatus(results, TestCaseRunStatus.PASSED);
    final int failedCount = countByStatus(results, TestCaseRunStatus.FAILED);
    return ImmutableTestSuiteSummary.builder()
        .totalCount(results.size())
        .passedCount(passedCount)
        .failedCount(failedCount)
        .duration(duration)
        .startDate(startDate)
        .build();
  }

  private static int countByStatus(
      final List<TestCaseFileSuiteResult> results, final TestCaseRunStatus status) {
    return (int) results.stream().filter(result -> result.getStatus() == status).count();
  }

  private static TestCoverage toTestCoverage(final CoverageRunReport run) {
    return ImmutableTestCoverage.builder()
        .processCoverages(run.getProcessCoverages())
        .decisionCoverages(run.getDecisionCoverages())
        .build();
  }

  private static TestCoverage toTestCoverage(final CoverageSuiteReport suite) {
    return ImmutableTestCoverage.builder()
        .processCoverages(suite.getProcessCoverages())
        .decisionCoverages(suite.getDecisionCoverages())
        .build();
  }
}
