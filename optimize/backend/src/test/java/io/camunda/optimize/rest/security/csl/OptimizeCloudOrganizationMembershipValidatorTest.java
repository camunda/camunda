/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

class OptimizeCloudOrganizationMembershipValidatorTest {

  private final OptimizeCloudOrganizationMembershipValidator validator =
      new OptimizeCloudOrganizationMembershipValidator("org-1");

  @Test
  void shouldAcceptAMemberWhateverTheRoles() {
    // given
    final var token =
        jwt(List.of(Map.of("id", "org-2", "roles", List.of("admin")), member("developer")));

    // when / then
    assertThat(validator.validate(token).hasErrors()).isFalse();
  }

  @Test
  void shouldRejectATokenOfAnotherOrganization() {
    // given
    final var token = jwt(List.of(Map.of("id", "org-2", "roles", List.of("owner"))));

    // when / then
    assertThat(validator.validate(token).hasErrors()).isTrue();
  }

  @Test
  void shouldAcceptATokenWithoutTheOrganizationsClaim() {
    // given: machine-to-machine tokens never carry the claim
    final var token = baseJwt().build();

    // when / then
    assertThat(validator.validate(token).hasErrors()).isFalse();
  }

  @Test
  void shouldRejectAClaimThatIsNotACollection() {
    // given
    final var token =
        baseJwt().claim(OptimizeCloudOrganizationValidator.ORGANIZATIONS_CLAIM, "org-1").build();

    // when / then
    assertThat(validator.validate(token).hasErrors()).isTrue();
  }

  private static Map<String, Object> member(final String role) {
    return Map.of("id", "org-1", "roles", List.of(role));
  }

  private static Jwt jwt(final List<Map<String, Object>> organizations) {
    return baseJwt()
        .claim(OptimizeCloudOrganizationValidator.ORGANIZATIONS_CLAIM, organizations)
        .build();
  }

  private static Jwt.Builder baseJwt() {
    final var now = Instant.now();
    return Jwt.withTokenValue("token")
        .header("alg", "none")
        .issuedAt(now)
        .expiresAt(now.plusSeconds(300))
        .subject("user");
  }
}
