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
import io.camunda.zeebe.config.foreign.ForeignProperties;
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

  /**
   * The settings of the client that hold free text and are printed. A setting of another type, such
   * as a number or a duration, cannot hold a credential and needs no entry.
   */
  private static final Set<String> FREE_TEXT_CLIENT_SETTINGS =
      Set.of(
          "grpc-address",
          "rest-address",
          "override-authority",
          "tenant-id",
          "physical-tenant-id",
          "worker.defaults.type",
          "worker.defaults.name",
          "worker.defaults.fetch-variables",
          "worker.defaults.tenant-ids");

  /**
   * The settings of the load tester that hold free text and are printed: names of queries, messages
   * and processes, ids, paths of files, and addresses, which are printed without their path and
   * user information. Somebody checked that none of them holds a credential.
   */
  private static final Set<String> FREE_TEXT_LOAD_TESTER_SETTINGS =
      Set.of(
          "disabled-queries",
          "disabled-queries-list",
          "optimize.base-url",
          "optimize.keycloak-url",
          "optimize.process-definition-key",
          "optimize.realm",
          "starter.bpmn-xml-path",
          "starter.business-key",
          "starter.extra-bpmn-models",
          "starter.msg-name",
          "starter.payload-path",
          "starter.process-id",
          "worker.correlation-key-variable-name",
          "worker.message-name",
          "worker.payload-path");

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
            "optimize.client-id", "optimize.client-secret", "optimize.audience");
  }

  @Test
  void shouldPrintTheFreeTextSettingsOfTheClientThatAreListedAndNoOther() {
    // when
    final var freeText = EffectiveConfigListener.walk(new CamundaClientProperties()).freeText();

    // then
    assertThat(freeText)
        .as(
            "settings of the client that hold free text and are printed: a text setting that the"
                + " client adds is not printed until it is listed in CLIENT_TEXT_SETTINGS, and a"
                + " listed one that the client removes fails here")
        .containsExactlyInAnyOrderElementsOf(FREE_TEXT_CLIENT_SETTINGS);
  }

  @Test
  void shouldPrintNoFreeTextSettingOfTheLoadTesterThatNobodyListed() {
    // when
    final var freeText = EffectiveConfigListener.walk(new LoadTesterProperties()).freeText();

    // then
    assertThat(freeText)
        .as(
            "settings of the load tester that hold free text and are printed: one that is added"
                + " is printed as soon as it is set, so decide here that it cannot hold a"
                + " credential, or hide it in HIDDEN_SETTINGS")
        .containsExactlyInAnyOrderElementsOf(FREE_TEXT_LOAD_TESTER_SETTINGS);
  }

  @Test
  void shouldNotPrintAFreeTextSettingOfAClassThatTheLoadTesterDoesNotOwn() {
    // when
    final var settings = EffectiveConfigListener.walk(new ForeignProperties());

    // then
    assertThat(settings.printed().keySet()).containsExactlyInAnyOrder("threads", "timeout");
    assertThat(settings.notPrinted()).containsExactlyInAnyOrder("label", "labels", "address");
    assertThat(settings.freeText()).isEmpty();
  }
}
