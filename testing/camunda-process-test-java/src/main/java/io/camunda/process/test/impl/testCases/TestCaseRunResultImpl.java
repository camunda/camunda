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

import io.camunda.process.test.api.testCases.TestCase;
import io.camunda.process.test.api.testCases.TestCaseFailure;
import io.camunda.process.test.api.testCases.TestCaseRunResult;
import java.time.Duration;
import java.util.Optional;

public final class TestCaseRunResultImpl implements TestCaseRunResult {

  private final TestCase testCase;
  private final Duration duration;
  private final TestCaseFailure failure;

  public TestCaseRunResultImpl(
      final TestCase testCase, final Duration duration, final TestCaseFailure failure) {
    this.testCase = testCase;
    this.duration = duration;
    this.failure = failure;
  }

  @Override
  public TestCase getTestCase() {
    return testCase;
  }

  @Override
  public Duration getDuration() {
    return duration;
  }

  @Override
  public boolean isPassed() {
    return failure == null;
  }

  @Override
  public Optional<TestCaseFailure> getFailure() {
    return Optional.ofNullable(failure);
  }

  @Override
  public String toString() {
    return "TestCaseRunResult{testCase="
        + testCase.getName()
        + ", duration="
        + duration
        + ", failure="
        + failure
        + '}';
  }
}
