/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.search.connect.configuration;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Arrays;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

@Isolated("Changes the JVM default locale")
public class DatabaseTypeTest {
  @Test
  public void stringValuesShouldMatchEnum() {
    assertThat(DatabaseConfig.ELASTICSEARCH).isEqualTo(DatabaseType.ELASTICSEARCH.toString());
    assertThat(DatabaseConfig.OPENSEARCH).isEqualTo(DatabaseType.OPENSEARCH.toString());
    assertThat(DatabaseConfig.RDBMS).isEqualTo(DatabaseType.RDBMS.toString());
    assertThat(DatabaseConfig.NONE).isEqualTo(DatabaseType.NONE.toString());
  }

  @EnumSource(DatabaseType.class)
  @ParameterizedTest
  public void shouldBeCreatedCaseInsensitive(final DatabaseType databaseType) {
    assertThat(DatabaseType.from(databaseType.name().toLowerCase())).isEqualTo(databaseType);
  }

  // In Turkish and Azerbaijani, "i" upper-cases to a dotted "İ", so "elasticsearch" would not
  // match.
  @ValueSource(strings = {"tr", "az"})
  @ParameterizedTest
  public void shouldBeCreatedIndependentlyOfDefaultLocale(final String languageTag) {
    // given
    final var previousLocale = Locale.getDefault();
    final var previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
    final var previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
    Locale.setDefault(Locale.forLanguageTag(languageTag));

    try {
      // when
      final var types =
          Arrays.stream(DatabaseType.values())
              .map(type -> DatabaseType.from(type.toString()))
              .toList();

      // then
      assertThat(types).containsExactly(DatabaseType.values());
    } finally {
      Locale.setDefault(previousLocale);
      Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale);
      Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
    }
  }

  @EnumSource(DatabaseType.class)
  @ParameterizedTest
  public void shouldReturnCorrectIsElasticSearch(final DatabaseType databaseType) {
    assertThat(databaseType.isElasticSearch())
        .isEqualTo(databaseType.toString().equals("elasticsearch"));
  }

  @EnumSource(DatabaseType.class)
  @ParameterizedTest
  public void shouldReturnCorrectIsOpensearch(final DatabaseType databaseType) {
    assertThat(databaseType.isOpenSearch()).isEqualTo(databaseType.toString().equals("opensearch"));
  }

  @EnumSource(DatabaseType.class)
  @ParameterizedTest
  public void shouldReturnCorrectIsRdbms(final DatabaseType databaseType) {
    assertThat(databaseType.isRdbms()).isEqualTo(databaseType.toString().equals("rdbms"));
  }

  @EnumSource(DatabaseType.class)
  @ParameterizedTest
  public void shouldReturnCorrectIsNone(final DatabaseType databaseType) {
    assertThat(databaseType.isNone()).isEqualTo(databaseType.toString().equals("none"));
  }
}
