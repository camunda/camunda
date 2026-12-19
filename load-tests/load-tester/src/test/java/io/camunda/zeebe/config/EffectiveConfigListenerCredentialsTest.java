/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.spring.properties.CamundaClientLegacyPropertiesMappingsLoader;
import io.camunda.client.spring.properties.CamundaClientProperties;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.bind.DataObjectPropertyName;
import org.springframework.mock.env.MockEnvironment;

/**
 * {@link EffectiveConfigListener} prints every setting that it does not hide, so a credential that
 * a release of the client adds, or that is added to the load tester, is printed unless somebody
 * hides it. These tests set every setting that the client and the load tester define, and fail when
 * one that looks like a credential is printed, so that it is hidden before it is released.
 */
class EffectiveConfigListenerCredentialsTest {

  private static final String VALUE = "plain-value";

  private static final Pattern LOOKS_LIKE_A_CREDENTIAL =
      Pattern.compile(
          "secret|password|passphrase|token|credential|cert|key|auth|audience|issuer|scope"
              + "|username|keystore|truststore|assertion",
          Pattern.CASE_INSENSITIVE);

  private static final Set<String> NOT_CREDENTIALS =
      Set.of(
          "camunda.client.auth.method",
          "camunda.client.override-authority",
          "camunda.client.zeebe.override-authority",
          "load-tester.optimize.keycloak-url",
          "load-tester.optimize.process-definition-key",
          "load-tester.starter.business-key",
          "load-tester.worker.correlation-key-variable-name");

  private static final List<String> HIDDEN_CLIENT_SETTINGS =
      List.of(
          "camunda.client.auth.",
          "camunda.client.mtls.",
          "camunda.client.cloud.",
          "camunda.client.cluster-variables.",
          "camunda.client.deployment.",
          "camunda.client.ca-certificate-path");

  private static final Set<String> HIDDEN_LOAD_TESTER_SETTINGS =
      Set.of(
          "load-tester.optimize.client-id",
          "load-tester.optimize.client-secret",
          "load-tester.optimize.audience");

  @Test
  void shouldNotPrintASettingOfTheClientThatLooksLikeACredential() {
    // given
    final var settings = settingsOf("camunda.client", CamundaClientProperties.class);

    // when
    final var printed = printedAfterSetting(settings);

    // then
    assertThat(printed)
        .contains("camunda.client.max-http-connections", "camunda.client.rest-address")
        .as("settings of the client that look like a credential and are printed")
        .filteredOn(name -> LOOKS_LIKE_A_CREDENTIAL.matcher(name).find())
        .filteredOn(name -> !NOT_CREDENTIALS.contains(name))
        .isEmpty();
  }

  @Test
  void shouldNotPrintASettingOfTheClientThatIsSetByALegacyNameAndLooksLikeACredential() {
    // given
    final var legacyNames = new TreeSet<String>();
    CamundaClientLegacyPropertiesMappingsLoader.load()
        .forEach(
            mapping ->
                mapping.getLegacyPropertyNames().stream()
                    .filter(name -> name.startsWith("camunda.client."))
                    .forEach(legacyNames::add));

    // when
    final var printed = printedAfterSetting(legacyNames);

    // then
    assertThat(printed)
        .contains("camunda.client.zeebe.rest-address")
        .as("legacy settings of the client that look like a credential and are printed")
        .filteredOn(name -> LOOKS_LIKE_A_CREDENTIAL.matcher(name).find())
        .filteredOn(name -> !NOT_CREDENTIALS.contains(name))
        .isEmpty();
  }

  @Test
  void shouldNotPrintASettingOfALoadTesterThatLooksLikeACredential() {
    // given
    final var settings = settingsOf("load-tester", LoadTesterProperties.class);

    // when
    final var printed = printedAfterSetting(settings);

    // then
    assertThat(printed)
        .contains("load-tester.starter.rate", "load-tester.optimize.base-url")
        .as("settings of the load tester that look like a credential and are printed")
        .filteredOn(name -> LOOKS_LIKE_A_CREDENTIAL.matcher(name).find())
        .filteredOn(name -> !NOT_CREDENTIALS.contains(name))
        .isEmpty();
  }

  @Test
  void shouldPrintEverySettingOfTheLoadTesterButTheCredentialsOfOptimize() {
    // given
    final var settings = settingsOf("load-tester", LoadTesterProperties.class);

    // when
    final var printed = printedAfterSetting(settings);

    // then
    final var notPrinted = new TreeSet<>(settings);
    notPrinted.removeAll(printed);
    assertThat(notPrinted)
        .as("settings of the load tester that are not printed")
        .isSubsetOf(HIDDEN_LOAD_TESTER_SETTINGS);
  }

  @Test
  void shouldPrintEverySettingOfTheClientButTheCredentialsAndTheirSections() {
    // given
    final var settings = settingsOf("camunda.client", CamundaClientProperties.class);

    // when
    final var printed = printedAfterSetting(settings);

    // then
    final var notPrinted = new TreeSet<>(settings);
    notPrinted.removeAll(printed);
    notPrinted.removeIf(name -> HIDDEN_CLIENT_SETTINGS.stream().anyMatch(name::startsWith));
    assertThat(notPrinted).as("settings of the client that are not printed").isEmpty();
  }

  /** The names that are printed when every one of the settings is set, each to {@link #VALUE}. */
  private static Set<String> printedAfterSetting(final Set<String> settings) {
    final var environment = new MockEnvironment();
    settings.forEach(name -> environment.setProperty(name, VALUE));
    final var printed = new TreeSet<String>();
    Arrays.stream(EffectiveConfigListener.describe(environment).split(", "))
        .map(entry -> entry.substring(0, entry.indexOf('=')))
        .forEach(printed::add);
    return printed;
  }

  private static Set<String> settingsOf(final String prefix, final Class<?> type) {
    final var settings = new TreeSet<String>();
    for (final var property : BeanUtils.getPropertyDescriptors(type)) {
      if (property.getWriteMethod() != null) {
        final var name = prefix + "." + DataObjectPropertyName.toDashedForm(property.getName());
        final var propertyType = property.getPropertyType();
        if (!propertyType.isEnum() && propertyType.getPackageName().equals(type.getPackageName())) {
          settings.addAll(settingsOf(name, propertyType));
        } else {
          settings.add(name);
        }
      }
    }
    return settings;
  }
}
