/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.alert;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import io.camunda.optimize.service.exceptions.OptimizeAlertEmailValidationException;
import java.util.List;
import org.junit.jupiter.api.Test;

class EnteredAlertRecipientValidatorTest {

  private final EnteredAlertRecipientValidator underTest = new EnteredAlertRecipientValidator();

  @Test
  void shouldAcceptEmailAddresses() {
    assertThatNoException()
        .isThrownBy(() -> underTest.validateAlertRecipientEmailAddresses(List.of("a@example.com")));
  }

  @Test
  void shouldRejectRecipientsThatAreNoEmailAddress() {
    // when
    final var thrown =
        catchThrowableOfType(
            OptimizeAlertEmailValidationException.class,
            () -> underTest.validateAlertRecipientEmailAddresses(List.of("a@example.com", "bob")));

    // then
    assertThat(thrown.getAlertEmails()).containsExactly("bob");
  }
}
