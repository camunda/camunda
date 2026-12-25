/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.spring.properties.CamundaClientProperties;
import java.util.Set;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * {@link EffectiveConfigListener} prints the settings that the properties of the client and of the
 * load tester define, except the ones that it hides. A credential that a release of the client
 * adds, or that is added to the load tester, is printed unless somebody hides it. These tests read
 * the settings from the properties classes, so they fail when a setting that looks like a
 * credential is printed, and when a setting is not printed that nobody decided to hide, so that a
 * credential is hidden before it is released.
 */
class EffectiveConfigListenerCredentialsTest {

  private static final Pattern LOOKS_LIKE_A_CREDENTIAL =
      Pattern.compile(
          "secret|password|passphrase|token|credential|cert|key|auth|audience|issuer|scope"
              + "|username|keystore|truststore|assertion",
          Pattern.CASE_INSENSITIVE);

  /** The settings of a properties class whose name looks like a credential and that are not one. */
  private static final Set<String> NOT_CREDENTIALS =
      Set.of(
          "override-authority",
          "optimize.keycloak-url",
          "optimize.process-definition-key",
          "starter.business-key",
          "worker.correlation-key-variable-name");

  /** The settings of the client that are not printed, as they hold a credential or locate one. */
  private static final Set<String> HIDDEN_CLIENT_SETTINGS =
      Set.of("auth", "mtls", "cloud", "cluster-variables", "deployment", "ca-certificate-path");

  private static final Set<String> HIDDEN_LOAD_TESTER_SETTINGS =
      Set.of("optimize.client-id", "optimize.client-secret", "optimize.audience");

  @Test
  void shouldNotPrintASettingOfTheClientThatLooksLikeACredential() {
    // when
    final var printed = EffectiveConfigListener.walk(new CamundaClientProperties()).printed();

    // then
    assertThat(printed.keySet())
        .contains("max-http-connections", "rest-address", "worker.defaults.max-jobs-active")
        .as("settings of the client that look like a credential and are printed")
        .filteredOn(name -> LOOKS_LIKE_A_CREDENTIAL.matcher(name).find())
        .filteredOn(name -> !NOT_CREDENTIALS.contains(name))
        .isEmpty();
  }

  @Test
  void shouldNotPrintASettingOfTheLoadTesterThatLooksLikeACredential() {
    // when
    final var printed = EffectiveConfigListener.walk(new LoadTesterProperties()).printed();

    // then
    assertThat(printed.keySet())
        .contains("starter.rate", "optimize.base-url", "worker.completion-delay")
        .as("settings of the load tester that look like a credential and are printed")
        .filteredOn(name -> LOOKS_LIKE_A_CREDENTIAL.matcher(name).find())
        .filteredOn(name -> !NOT_CREDENTIALS.contains(name))
        .isEmpty();
  }

  @Test
  void shouldHideNoSettingOfTheClientButTheCredentialsAndTheirSections() {
    // when
    final var notPrinted = EffectiveConfigListener.walk(new CamundaClientProperties()).notPrinted();

    // then
    assertThat(notPrinted)
        .as("settings of the client that are not printed")
        .containsExactlyInAnyOrderElementsOf(HIDDEN_CLIENT_SETTINGS);
  }

  @Test
  void shouldHideNoSettingOfTheLoadTesterButTheCredentialsOfOptimize() {
    // when
    final var notPrinted = EffectiveConfigListener.walk(new LoadTesterProperties()).notPrinted();

    // then
    assertThat(notPrinted)
        .as("settings of the load tester that are not printed")
        .containsExactlyInAnyOrderElementsOf(HIDDEN_LOAD_TESTER_SETTINGS);
  }

  @Test
  void shouldPrintOnlyTheSectionsOfTheClientThatAreListed() {
    // when
    final var printed = EffectiveConfigListener.walk(new CamundaClientProperties()).printed();

    // then
    assertThat(printed.keySet())
        .as("settings of the client that sit in a section")
        .filteredOn(name -> name.contains("."))
        .allMatch(name -> name.startsWith("worker.defaults."));
  }

  @Test
  void shouldHideTheSettingsThatAreNotInASectionOfTheirOwn() {
    // then
    assertThat(EffectiveConfigListener.HIDDEN_SETTINGS)
        .containsExactlyInAnyOrder(
            "ca-certificate-path",
            "optimize.client-id",
            "optimize.client-secret",
            "optimize.audience");
  }
}
