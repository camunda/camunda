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
package io.camunda.zeebe.protocol.record.value;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import java.util.function.Function;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

final class NestedRecordValueTest {

  @ParameterizedTest(name = "{0}")
  @MethodSource("valueBuilders")
  void shouldKeepTheProvidedRecordValue(
      final String valueType, final Function<RecordValue, RecordValue> buildValue) {
    // given
    final RecordValue recordValue = new TestRecordValue("some payload");

    // when
    final RecordValue builtValue = buildValue.apply(recordValue);

    // then
    assertThat(builtValue).isSameAs(recordValue).hasToString("some payload");
  }

  /**
   * Builds each of the immutable value types that wrap a {@link RecordValue} attribute and returns
   * the attribute it stored, so the test can check what a caller reads back.
   */
  private static Stream<Arguments> valueBuilders() {
    return Stream.of(
        Arguments.of(
            "NestedRecordValue",
            (Function<RecordValue, RecordValue>)
                value ->
                    ImmutableNestedRecordValue.builder()
                        .withValueType(ValueType.JOB)
                        .withIntent(JobIntent.CREATED)
                        .withRecordValue(value)
                        .build()
                        .getRecordValue()),
        Arguments.of(
            "BufferedCommandRecordValue",
            (Function<RecordValue, RecordValue>)
                value ->
                    ImmutableBufferedCommandRecordValue.builder()
                        .withCommandValue(value)
                        .build()
                        .getCommandValue()),
        Arguments.of(
            "CommandDistributionRecordValue",
            (Function<RecordValue, RecordValue>)
                value ->
                    ImmutableCommandDistributionRecordValue.builder()
                        .withCommandValue(value)
                        .build()
                        .getCommandValue()));
  }

  private static final class TestRecordValue implements RecordValue {
    private final String payload;

    private TestRecordValue(final String payload) {
      this.payload = payload;
    }

    @Override
    public String toString() {
      return payload;
    }
  }
}
