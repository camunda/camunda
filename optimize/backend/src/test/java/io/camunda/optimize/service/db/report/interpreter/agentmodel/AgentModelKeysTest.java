/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.db.report.interpreter.agentmodel;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AgentModelKeysTest {

  @Test
  void shouldKeyModelByProviderAndModel() {
    // when / then
    assertThat(AgentModelKeys.key("openai", "gpt-4o")).isEqualTo("openai:gpt-4o");
  }

  @Test
  void shouldKeepColonsInModel() {
    // when / then
    assertThat(AgentModelKeys.key("ollama", "llama3:8b")).isEqualTo("ollama:llama3:8b");
  }

  @Test
  void shouldNotShareKeyWhenProviderContainsSeparator() {
    // when
    final String colonInProvider = AgentModelKeys.key("a:b", "c");
    final String colonInModel = AgentModelKeys.key("a", "b:c");

    // then
    assertThat(colonInProvider).isEqualTo("a%3Ab:c");
    assertThat(colonInModel).isEqualTo("a:b:c");
  }

  @Test
  void shouldNotShareKeyWhenProviderContainsEscapeCharacter() {
    // when / then
    assertThat(AgentModelKeys.key("a%3Ab", "c")).isNotEqualTo(AgentModelKeys.key("a:b", "c"));
  }
}
