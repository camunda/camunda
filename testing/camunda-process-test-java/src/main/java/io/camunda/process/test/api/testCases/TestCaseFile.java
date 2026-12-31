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

/** A {@link TestCase} together with the name of the file it was read from. */
@Value.Immutable
@JsonDeserialize(builder = ImmutableTestCaseFile.Builder.class)
public interface TestCaseFile {

  /**
   * Creates a test case file.
   *
   * @param fileName the name of the file that contains the test case
   * @param testCase the test case
   * @return the test case file
   */
  static TestCaseFile of(final String fileName, final TestCase testCase) {
    return ImmutableTestCaseFile.builder().fileName(fileName).testCase(testCase).build();
  }

  /**
   * Returns the name of the file that contains the test case. It identifies the test case in the
   * {@link TestSuiteRunResult}, together with the name of the test case.
   *
   * @return the file name
   */
  String getFileName();

  /**
   * Returns the test case.
   *
   * @return the test case
   */
  TestCase getTestCase();
}
