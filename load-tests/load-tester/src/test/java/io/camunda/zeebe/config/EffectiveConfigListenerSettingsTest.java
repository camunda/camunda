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
import io.camunda.zeebe.config.EffectiveConfigListener.Setting;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;
import org.springframework.beans.BeanUtils;
import org.springframework.boot.context.properties.bind.DataObjectPropertyName;

/**
 * A setting that is not listed in {@link EffectiveConfigListener} is never printed, so a new
 * setting of the load tester would be missing from the log line without anybody noticing. These
 * tests make adding one a decision: print it, or hide it here.
 */
class EffectiveConfigListenerSettingsTest {

  private static final Set<String> HIDDEN_LOAD_TESTER_SETTINGS =
      Set.of(
          "load-tester.optimize.client-id",
          "load-tester.optimize.client-secret",
          "load-tester.optimize.audience");

  private static final String OPTIMIZE_SETTINGS = "load-tester.optimize.";

  private static final Set<String> SETTINGS_OF_NAMED_CLIENTS_ONLY =
      Set.of("camunda.client.primary");

  private static final Set<String> CLIENT_SETTINGS_OF_NEWER_RELEASES_ONLY =
      Set.of(
          "camunda.client.use-client-side-load-balancing",
          "camunda.client.physical-tenant-id",
          "camunda.client.prefix-physical-tenant-path",
          "camunda.client.worker.defaults.stream-inactivity-timeout",
          "camunda.client.worker.defaults.with-lease",
          "camunda.client.worker.defaults.tenant-filter",
          "camunda.client.worker.defaults.retry-backoff");

  private static final List<String> NOT_PRINTED_CLIENT_SETTINGS =
      List.of(
          "camunda.client.auth.",
          "camunda.client.mtls.",
          "camunda.client.cloud.",
          "camunda.client.ca-certificate-path",
          "camunda.client.deployment.",
          "camunda.client.cluster-variables.",
          "camunda.client.use-bare-object-mapper",
          "camunda.client.worker.override");

  @Test
  void shouldPrintOrHideEverySettingOfTheLoadTester() {
    // given
    final var existing = settingsOf("load-tester", LoadTesterProperties.class);
    final var listed = names("load-tester", EffectiveConfigListener.LOAD_TESTER_SETTINGS);

    // when
    final var unclassified = new TreeSet<>(existing);
    unclassified.removeAll(listed);
    unclassified.removeAll(HIDDEN_LOAD_TESTER_SETTINGS);

    // then
    assertThat(unclassified)
        .as("settings that EffectiveConfigListener neither prints nor hides")
        .isEmpty();
  }

  @Test
  void shouldOnlyListSettingsOfTheLoadTesterThatExist() {
    // given
    final var existing = settingsOf("load-tester", LoadTesterProperties.class);
    final var hasOptimizeSettings =
        existing.stream().anyMatch(n -> n.startsWith(OPTIMIZE_SETTINGS));

    // when
    final var listed =
        new TreeSet<>(names("load-tester", EffectiveConfigListener.LOAD_TESTER_SETTINGS));
    final var hidden = new TreeSet<>(HIDDEN_LOAD_TESTER_SETTINGS);
    if (!hasOptimizeSettings) {
      listed.removeIf(n -> n.startsWith(OPTIMIZE_SETTINGS));
      hidden.removeIf(n -> n.startsWith(OPTIMIZE_SETTINGS));
    }

    // then
    assertThat(listed).isSubsetOf(existing);
    assertThat(hidden).isSubsetOf(existing);
  }

  @Test
  void shouldPrintOrHideEverySettingOfTheClient() {
    // given
    final var existing = settingsOf("camunda.client", CamundaClientProperties.class);
    final var listed = names("camunda.client", EffectiveConfigListener.CLIENT_SETTINGS);

    // when
    final var unclassified = new TreeSet<>(existing);
    unclassified.removeAll(listed);
    unclassified.removeIf(name -> NOT_PRINTED_CLIENT_SETTINGS.stream().anyMatch(name::startsWith));

    // then
    assertThat(unclassified)
        .as("settings that EffectiveConfigListener neither prints nor hides")
        .isEmpty();
  }

  @Test
  void shouldOnlyListSettingsOfTheClientThatExist() {
    // given
    final var existing = settingsOf("camunda.client", CamundaClientProperties.class);

    // when
    final var listed =
        new TreeSet<>(names("camunda.client", EffectiveConfigListener.CLIENT_SETTINGS));
    listed.removeAll(SETTINGS_OF_NAMED_CLIENTS_ONLY);
    listed.removeAll(CLIENT_SETTINGS_OF_NEWER_RELEASES_ONLY);

    // then
    assertThat(listed).isSubsetOf(existing);
  }

  private static Set<String> names(final String prefix, final List<Setting> settings) {
    return settings.stream()
        .map(setting -> prefix + "." + setting.name())
        .collect(Collectors.toCollection(TreeSet::new));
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
