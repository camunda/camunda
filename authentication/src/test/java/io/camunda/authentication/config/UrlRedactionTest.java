/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

final class UrlRedactionTest {

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "https://idp.example.com/realms/x/certs|https://idp.example.com/realms/x/certs",
        "https://user:s3cret@idp.example.com/certs|https://…@idp.example.com/certs",
        "https://us@er:s3cret@idp.example.com/certs|https://…@idp.example.com/certs",
        "https://idp.example.com/certs?token=s3cret|https://idp.example.com/certs…",
        "https://idp.example.com/certs#access_token=s3cret|https://idp.example.com/certs#…",
        "https://u:s3cret@idp.example.com/certs?a=s3cret#b=s3cret|https://…@idp.example.com/certs…#…",
        "//u:s3cret@idp.example.com/certs|//…@idp.example.com/certs",
        "u:s3cret@idp.example.com/certs|…@idp.example.com/certs",
        "//u:s3cret@idp.example.com/certs?next=https://other.test|//…@idp.example.com/certs…",
        "u:s3cret@idp.example.com/certs?next=https://other.test|…@idp.example.com/certs…",
        "' https://u:s3cret@idp.example.com/certs'|' https://…@idp.example.com/certs'",
        "\"https://u:s3cret@idp.example.com/certs\"|\"https://…@idp.example.com/certs\"",
        "${X}https://u:s3cret@idp.example.com/certs|${X}https://…@idp.example.com/certs",
        "/https://u:s3cret@idp.example.com/certs|/https://…@idp.example.com/certs",
        "https://idp.example.com/users/@me/certs|https://idp.example.com/users/@me/certs",
        "https://idp.example.com/certs?x=a@s3cret|https://idp.example.com/certs…",
        "https://idp.example.com/certs#|https://idp.example.com/certs#",
        "/goodbye|/goodbye",
        "goodbye|goodbye"
      })
  void shouldKeepSchemeHostAndPathAndDropEverythingElseThatCanCarryASecret(
      final String url, final String expected) {
    // when
    final var redacted = UrlRedaction.redact(url);

    // then
    assertThat(redacted).isEqualTo(expected).doesNotContain("s3cret");
  }

  @Test
  void shouldEscapeControlCharactersSoAValueCannotForgeALogLine() {
    // when
    final var redacted =
        UrlRedaction.redact("https://idp.example.com/a\r\nWARN forged\u2028b\u2029c\u0085d");

    // then
    assertThat(redacted)
        .isEqualTo("https://idp.example.com/a\\u000d\\u000aWARN forged\\u2028b\\u2029c\\u0085d");
  }

  @Test
  void shouldPassNullAndEmptyThrough() {
    // when
    final var redactedNull = UrlRedaction.redact(null);
    final var redactedEmpty = UrlRedaction.redact("");

    // then
    assertThat(redactedNull).isNull();
    assertThat(redactedEmpty).isEmpty();
  }
}
