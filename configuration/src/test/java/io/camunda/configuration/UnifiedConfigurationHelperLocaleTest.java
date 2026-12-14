/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration;

import static io.camunda.configuration.UnifiedConfigurationHelper.BackwardsCompatibilityMode.SUPPORTED;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.ResolvableType;
import org.springframework.mock.env.MockEnvironment;

/**
 * Legacy keys are also looked up in kebab case. In Turkish and Azerbaijani, {@code "I"} lower-cases
 * to a dotless {@code "ı"}, which yields a key that matches nothing or that Spring rejects.
 */
@Isolated("Changes the JVM default locale")
final class UnifiedConfigurationHelperLocaleTest {

  private static final String NEW_PROPERTY = "modern.prop";
  private static final ResolvableType STRING_LIST =
      ResolvableType.forClassWithGenerics(List.class, String.class);

  private final Locale previousLocale = Locale.getDefault();
  private final Locale previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
  private final Locale previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
  private MockEnvironment environment;

  @BeforeEach
  void setUp() {
    environment = new MockEnvironment();
    UnifiedConfigurationHelper.setCustomEnvironment(environment);
  }

  @AfterEach
  void tearDown() {
    UnifiedConfigurationHelper.setCustomEnvironment(null);
    Locale.setDefault(previousLocale);
    Locale.setDefault(Locale.Category.DISPLAY, previousDisplayLocale);
    Locale.setDefault(Locale.Category.FORMAT, previousFormatLocale);
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldKeepNewListWhenLegacyListIsUnset(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));

    // when
    final List<String> result =
        UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
            NEW_PROPERTY,
            List.of("newItem"),
            STRING_LIST,
            SUPPORTED,
            Set.of("legacy.ignoreFilesInTarget"));

    // then
    assertThat(result).containsExactly("newItem");
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldReadLegacyListFromKebabCaseKey(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    environment.setProperty("legacy.ignore-files-in-target", "legacyItem1,legacyItem2");

    // when
    final List<String> result =
        UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
            NEW_PROPERTY,
            Collections.emptyList(),
            STRING_LIST,
            SUPPORTED,
            Set.of("legacy.ignoreFilesInTarget"));

    // then
    assertThat(result).containsExactly("legacyItem1", "legacyItem2");
  }

  @ParameterizedTest
  @ValueSource(strings = {"tr", "az"})
  void shouldReadLegacyValueFromKebabCaseKey(final String languageTag) {
    // given
    Locale.setDefault(Locale.forLanguageTag(languageTag));
    environment.setProperty("legacy.max-idle-time", "legacyValue");

    // when
    final String result =
        UnifiedConfigurationHelper.validateLegacyConfigurationUnsafe(
            NEW_PROPERTY, null, String.class, SUPPORTED, Set.of("legacy.maxIdleTime"));

    // then
    assertThat(result).isEqualTo("legacyValue");
  }
}
