/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.util.configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class AgenticPhase2ConfigurationTest {

  @Test
  void shouldBindTheFlagAsDisabledFromTheShippedConfiguration() {
    // given the configuration Optimize ships
    final ConfigurationService configurationService =
        ConfigurationServiceBuilder.createDefaultConfiguration();

    // when
    final AgenticPhase2Configuration phase2 = configurationService.getAgenticPhase2Configuration();

    // then the raw value proves the key binds from service-config.yaml, since a missing key
    // would also read as disabled
    assertThat(phase2.getEnabled()).isNotNull().isFalse();
    assertThat(phase2.isEnabled()).isFalse();
  }

  @Test
  void shouldTreatAbsentConfigurationAsDisabled() {
    // given the flag was never set
    final var phase2 = new AgenticPhase2Configuration();

    // when / then an unreleased feature stays off
    assertThat(phase2.isEnabled()).isFalse();
  }

  @Test
  void shouldHonourAnExplicitTrue() {
    // given
    final var phase2 = new AgenticPhase2Configuration();
    phase2.setEnabled(true);

    // when / then
    assertThat(phase2.isEnabled()).isTrue();
  }

  @Test
  void shouldBindTheEnrichmentIntervalFromTheShippedConfiguration() {
    // given the configuration Optimize ships
    final ConfigurationService configurationService =
        ConfigurationServiceBuilder.createDefaultConfiguration();

    // when
    final AgenticPhase2Configuration phase2 = configurationService.getAgenticPhase2Configuration();

    // then
    assertThat(phase2.getEnrichmentIntervalInSeconds()).isEqualTo(10);
  }

  @Test
  void shouldUseTheDefaultEnrichmentIntervalWhenItIsAbsent() {
    // given the interval was never set
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();

    // when / then
    assertThat(phase2.getEnrichmentIntervalInSeconds())
        .isEqualTo(AgenticPhase2Configuration.DEFAULT_ENRICHMENT_INTERVAL_IN_SECONDS);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, -1})
  void shouldRejectAnEnrichmentIntervalBelowOneSecond(final int interval) {
    // given
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();
    phase2.setEnrichmentIntervalInSeconds(interval);

    // when / then
    assertThatThrownBy(phase2::validate)
        .isInstanceOf(OptimizeConfigurationException.class)
        .hasMessage(
            "agentic.phase2.enrichmentIntervalInSeconds must be at least 1, but is " + interval);
  }

  @Test
  void shouldAcceptAnEnrichmentIntervalOfOneSecond() {
    // given
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();
    phase2.setEnrichmentIntervalInSeconds(1);

    // when / then
    assertThatNoException().isThrownBy(phase2::validate);
  }

  @Test
  void shouldAcceptAnAbsentEnrichmentInterval() {
    // given the interval was never set, so the default applies
    final AgenticPhase2Configuration phase2 = new AgenticPhase2Configuration();

    // when / then
    assertThatNoException().isThrownBy(phase2::validate);
  }
}
