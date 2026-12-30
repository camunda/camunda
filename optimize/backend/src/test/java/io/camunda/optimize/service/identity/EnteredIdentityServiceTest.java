/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

import io.camunda.optimize.dto.optimize.UserDto;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import org.junit.jupiter.api.Test;

class EnteredIdentityServiceTest {

  private final EnteredIdentityService underTest =
      new EnteredIdentityService(
          mock(ConfigurationService.class, RETURNS_DEEP_STUBS), mock(CCSMTokenService.class));

  @Test
  void shouldTakeTheEnteredValueAsTheUser() {
    // when
    final var withEmail = underTest.getUserById("alice@example.com");
    final var withoutEmail = underTest.getUserById("alice");

    // then
    assertThat(withEmail).map(UserDto::getEmail).contains("alice@example.com");
    assertThat(withoutEmail).map(UserDto::getId).contains("alice");
    assertThat(withoutEmail.map(UserDto::getEmail)).isEmpty();
  }

  @Test
  void shouldFindNoIdentitiesToPickFrom() {
    // when
    final var found = underTest.searchForIdentitiesAsUser("me", "bob", 10, false);

    // then
    assertThat(found.getResult()).isEmpty();
  }
}
