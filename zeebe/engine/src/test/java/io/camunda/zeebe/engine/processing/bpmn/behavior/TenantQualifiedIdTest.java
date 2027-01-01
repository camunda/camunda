/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TenantQualifiedIdTest {

  @Test
  void shouldParseTenantAndProcessId() {
    // when
    final var id = TenantQualifiedId.parse("billing/create-invoice");

    // then
    assertThat(id).contains(new TenantQualifiedId("billing", "create-invoice"));
  }

  @Test
  void shouldParseProcessWildcard() {
    // when
    final var id = TenantQualifiedId.parse("billing/*");

    // then
    assertThat(id).contains(new TenantQualifiedId("billing", "*"));
  }

  @ParameterizedTest
  @ValueSource(strings = {"billing", "/create-invoice", "billing/", "*/create-invoice", ""})
  void shouldRejectInvalidValue(final String value) {
    // when
    final var id = TenantQualifiedId.parse(value);

    // then
    assertThat(id).isEmpty();
  }

  @Test
  void shouldFormatAsTenantSlashProcess() {
    // when
    final var formatted = new TenantQualifiedId("billing", "create-invoice").format();

    // then
    assertThat(formatted).isEqualTo("billing/create-invoice");
  }

  @Test
  void shouldMatchProcessWildcardOnlyWithinItsTenant() {
    // given
    final var wildcard = new TenantQualifiedId("billing", "*");

    // then
    assertThat(wildcard.matches("billing", "create-invoice")).isTrue();
    assertThat(wildcard.matches("sales", "create-invoice")).isFalse();
  }

  @Test
  void shouldMatchExactPairOnly() {
    // given
    final var exact = new TenantQualifiedId("billing", "create-invoice");

    // then
    assertThat(exact.matches("billing", "create-invoice")).isTrue();
    assertThat(exact.matches("billing", "other")).isFalse();
  }
}
