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
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.optimize.dto.optimize.UserDto;
import io.camunda.optimize.service.security.CCSMTokenService;
import io.camunda.optimize.service.security.access.AccessStoreMode;
import io.camunda.optimize.service.util.configuration.ConfigurationService;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CCSMIdentityServiceTest {

  private final CCSMUserCache userCache = mock(CCSMUserCache.class);
  private final AccessStoreMode accessStoreMode = mock(AccessStoreMode.class);
  private final CCSMIdentityService underTest =
      new CCSMIdentityService(
          mock(ConfigurationService.class, RETURNS_DEEP_STUBS),
          mock(CCSMTokenService.class),
          userCache,
          accessStoreMode);

  @Test
  void shouldTakeTheEnteredValueAsTheUserWhenTheAccessStoreDecidesAccess() {
    // given
    when(accessStoreMode.isEnabled()).thenReturn(true);

    // when
    final var withEmail = underTest.getUserById("alice@example.com");
    final var withoutEmail = underTest.getUserById("alice");

    // then
    assertThat(withEmail).map(UserDto::getEmail).contains("alice@example.com");
    assertThat(withoutEmail).map(UserDto::getId).contains("alice");
    assertThat(withoutEmail.map(UserDto::getEmail)).isEmpty();
    verifyNoInteractions(userCache);
  }

  @Test
  void shouldAcceptOnlyEmailAddressesAsRecipientsWhenTheAccessStoreDecidesAccess() {
    // given
    when(accessStoreMode.isEnabled()).thenReturn(true);

    // when
    final var users = underTest.getUsersByEmail(Set.of("bob@example.com", "bob"));

    // then
    assertThat(users).extracting(UserDto::getEmail).containsExactly("bob@example.com");
    assertThat(underTest.searchForIdentitiesAsUser("me", "bob", 10, false).getResult()).isEmpty();
    verifyNoInteractions(userCache);
  }
}
