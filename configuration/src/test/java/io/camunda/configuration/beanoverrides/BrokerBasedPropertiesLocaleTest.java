/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.configuration.beanoverrides;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.Camunda;
import io.camunda.configuration.UnifiedConfigurationHelper;
import io.camunda.configuration.beans.BrokerBasedProperties;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.mock.env.MockEnvironment;

/**
 * The JVM takes its default locale from the host. In Turkish and Azerbaijani, {@code "i"}
 * upper-cases to a dotted {@code "İ"} and {@code "I"} lower-cases to a dotless {@code "ı"}, so any
 * case conversion of a property name or identifier that uses the default locale changes the broker
 * configuration or fails the start.
 */
@Isolated("Changes the JVM default locale")
final class BrokerBasedPropertiesLocaleTest {

  private final Locale previousLocale = Locale.getDefault();
  private final Locale previousDisplayLocale = Locale.getDefault(Locale.Category.DISPLAY);
  private final Locale previousFormatLocale = Locale.getDefault(Locale.Category.FORMAT);
  private MockEnvironment environment;

  @BeforeEach
  void setUp() {
    environment =
        new MockEnvironment()
            .withProperty("camunda.data.secondary-storage.type", "elasticsearch")
            .withProperty("camunda.processing.flow-control.request.algorithm", "fixed");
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
  void shouldBuildSamePropertiesAsUnderRootLocale(final String languageTag) {
    // given
    Locale.setDefault(Locale.ROOT);
    final BrokerBasedProperties expected = convert();
    Locale.setDefault(Locale.forLanguageTag(languageTag));

    // when
    final BrokerBasedProperties actual = convert();

    // then
    assertThat(actual).usingRecursiveComparison().isEqualTo(expected);
  }

  private BrokerBasedProperties convert() {
    final Camunda camunda = new Camunda();
    Binder.get(environment).bind(Camunda.PREFIX, Bindable.ofInstance(camunda));
    return BrokerBasedPropertiesOverride.convert(camunda);
  }
}
