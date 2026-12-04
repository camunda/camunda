/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.impl.broker.request;

import static io.camunda.zeebe.test.util.MsgPackUtil.asMsgPack;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.DynamicTest.dynamicTest;

import io.camunda.zeebe.gateway.cmd.InvalidVariableRequestException;
import io.camunda.zeebe.gateway.validation.VariableNameLimits;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.agrona.DirectBuffer;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

final class BrokerVariableNameLengthValidationTest {

  private static final int MAX_VARIABLE_NAME_LENGTH = 5;
  private static final VariableNameLimits LENGTH_LIMITS =
      VariableNameLimits.ofMaxLength(MAX_VARIABLE_NAME_LENGTH);
  private static final VariableNameLimits BYTE_LIMITS = new VariableNameLimits(100, 6);

  @Test
  void shouldRejectCompleteJobWithTooLongVariableName() {
    // when/then
    assertThatThrownBy(
            () ->
                new BrokerCompleteJobRequest(
                    1L,
                    asMsgPack("x".repeat(MAX_VARIABLE_NAME_LENGTH + 1), 1),
                    null,
                    LENGTH_LIMITS))
        .isInstanceOf(InvalidVariableRequestException.class)
        .hasMessageContaining("Expected variable names to be no longer than 5 characters")
        .hasMessageContaining("length 6");
  }

  @Test
  void shouldRejectCorrelateMessageWithTooLongVariableName() {
    // when/then
    assertThatThrownBy(
            () ->
                new BrokerCorrelateMessageRequest("message", "correlation-key", LENGTH_LIMITS)
                    .setVariables(asMsgPack("x".repeat(MAX_VARIABLE_NAME_LENGTH + 1), 1)))
        .isInstanceOf(InvalidVariableRequestException.class)
        .hasMessageContaining("Expected variable names to be no longer than 5 characters")
        .hasMessageContaining("length 6");
  }

  @Test
  void shouldRejectCreateProcessInstanceWithTooLongVariableName() {
    // when/then
    assertThatThrownBy(
            () ->
                new BrokerCreateProcessInstanceRequest(LENGTH_LIMITS)
                    .setVariables(asMsgPack("x".repeat(MAX_VARIABLE_NAME_LENGTH + 1), 1)))
        .isInstanceOf(InvalidVariableRequestException.class)
        .hasMessageContaining("Expected variable names to be no longer than 5 characters")
        .hasMessageContaining("length 6");
  }

  @Test
  void shouldRejectCompleteUserTaskWithTooLongVariableName() {
    // when/then
    assertThatThrownBy(
            () ->
                new BrokerUserTaskCompletionRequest(
                    1L, asMsgPack("x".repeat(MAX_VARIABLE_NAME_LENGTH + 1), 1), "", LENGTH_LIMITS))
        .isInstanceOf(InvalidVariableRequestException.class)
        .hasMessageContaining("Expected variable names to be no longer than 5 characters")
        .hasMessageContaining("length 6");
  }

  @Test
  void shouldAllowValidVariableNamesForCreateProcessInstanceWithResult() {
    // when/then
    assertThatCode(
            () ->
                new BrokerCreateProcessInstanceWithResultRequest(LENGTH_LIMITS)
                    .setVariables(asMsgPack("x".repeat(MAX_VARIABLE_NAME_LENGTH), 1)))
        .doesNotThrowAnyException();
  }

  @TestFactory
  Stream<DynamicTest> shouldRejectVariableNameOverByteLimit() {
    // given - 4 characters, but 8 bytes in UTF-8
    final var variables = asMsgPack("é".repeat(4), 1);

    // when/then
    return requestsWithVariables().entrySet().stream()
        .map(
            request ->
                dynamicTest(
                    request.getKey(),
                    () ->
                        assertThatThrownBy(() -> request.getValue().accept(variables))
                            .isInstanceOf(InvalidVariableRequestException.class)
                            .hasMessageContaining(
                                "Expected variable names to be no longer than 6 bytes in UTF-8")
                            .hasMessageContaining("found 'éééé' with 8 bytes")));
  }

  @Test
  void shouldReportTruncatedNameForVeryLongVariableName() {
    // given - the reported part is 50 characters, the rest must not appear in the message
    final var reported = "a".repeat(50);
    final var variableName = reported + "b".repeat(8_000);

    // when/then
    assertThatThrownBy(
            () ->
                new BrokerCreateProcessInstanceRequest(LENGTH_LIMITS)
                    .setVariables(asMsgPack(variableName, 1)))
        .isInstanceOf(InvalidVariableRequestException.class)
        .hasMessageContaining("found '" + reported + "…' with length 8050")
        .hasMessageNotContaining("bb")
        .message()
        .hasSizeLessThan(200);
  }

  @TestFactory
  Stream<DynamicTest> shouldAllowVariableNameAtByteLimit() {
    // given - 3 characters and 6 bytes in UTF-8
    final var variables = asMsgPack("é".repeat(3), 1);

    // when/then
    return requestsWithVariables().entrySet().stream()
        .map(
            request ->
                dynamicTest(
                    request.getKey(),
                    () ->
                        assertThatCode(() -> request.getValue().accept(variables))
                            .doesNotThrowAnyException()));
  }

  private static Map<String, Consumer<DirectBuffer>> requestsWithVariables() {
    return Map.of(
        "complete job",
        variables -> new BrokerCompleteJobRequest(1L, variables, null, BYTE_LIMITS),
        "correlate message",
        variables ->
            new BrokerCorrelateMessageRequest("message", "correlation-key", BYTE_LIMITS)
                .setVariables(variables),
        "create process instance",
        variables -> new BrokerCreateProcessInstanceRequest(BYTE_LIMITS).setVariables(variables),
        "create process instance with result",
        variables ->
            new BrokerCreateProcessInstanceWithResultRequest(BYTE_LIMITS).setVariables(variables),
        "complete user task",
        variables -> new BrokerUserTaskCompletionRequest(1L, variables, "", BYTE_LIMITS));
  }
}
