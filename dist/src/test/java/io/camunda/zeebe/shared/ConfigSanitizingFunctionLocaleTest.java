/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.shared;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.secrets.ConfigurationSanitization;
import io.camunda.zeebe.shared.ConfigSanitizingFunction.ConfigSanitizingProperties;
import java.util.List;
import java.util.Locale;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.actuate.endpoint.SanitizableData;

@Isolated("Changes the JVM default locale")
final class ConfigSanitizingFunctionLocaleTest {

  @ParameterizedTest
  @CsvSource({
    "CAMUNDA_CONNECTIONSTRING, connectionString",
    "CAMUNDA_LICENSE_KEY, license",
    "camunda.connectionstring, CONNECTIONSTRING"
  })
  void shouldSanitizeCaseInsensitivelyUnderTurkishLocale(final String key, final String keyword) {
    // given
    final var data = new SanitizableData(null, key, "sample-value");
    final var previousLocale = Locale.getDefault();
    final var previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
    final var previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);

    try {
      Locale.setDefault(Locale.forLanguageTag("tr"));
      final var function =
          new ConfigSanitizingFunction(
              new ConfigSanitizingProperties(List.of(keyword)), new ConfigurationSanitization());

      // when
      final var result = function.apply(data);

      // then
      assertThat(result.getValue()).isEqualTo(SanitizableData.SANITIZED_VALUE);
    } finally {
      Locale.setDefault(previousLocale);
      Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale);
      Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
    }
  }
}
