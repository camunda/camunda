/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class UrlRedactionTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "https://idp.example.com/realms/x/certs|https://idp.example.com/realms/x/certs",
        "https://idp.example.com|https://idp.example.com",
        "https://user:s3cret@idp.example.com/certs|https://…@idp.example.com/certs",
        "https://idp.example.com/certs?token=s3cret|https://idp.example.com/certs…",
        "https://idp.example.com/certs#access_token=s3cret|https://idp.example.com/certs#…",
        "https://idp.example.com/certs#|https://idp.example.com/certs#",
        "https://u:s3cret@idp.example.com:8443/certs?a=s3cret#b=s3cret|https://…@idp.example.com:8443/certs…#…",
        "https://[::1]:8080/certs|https://[::1]:8080/certs",
        "https://idp.example.com/users/@me/certs|https://idp.example.com/users/@me/certs",
        "https://idp.example.com/certs?x=a@s3cret|https://idp.example.com/certs…"
      })
  void shouldKeepSchemeHostPortAndPathAndDropEverythingElseThatCanCarryASecret(
      final String url, final String expected) throws Exception {
    // when
    final var redacted = UrlRedaction.redact(URI.create(url).toURL());

    // then
    assertThat(redacted).isEqualTo(expected).doesNotContain("s3cret");
  }
}
