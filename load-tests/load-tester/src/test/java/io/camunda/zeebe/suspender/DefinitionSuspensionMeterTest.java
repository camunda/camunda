/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.suspender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.zeebe.config.DefinitionSuspenderProperties;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.Test;

class DefinitionSuspensionMeterTest {

  private static final Instant FIRST_DUE = Instant.parse("2026-12-10T12:00:00Z");

  @Test
  void shouldSpreadTimersEvenlyFromFirstToLastInstance() {
    // given
    final var spread = Duration.ofMinutes(4);

    // when
    final var first = DefinitionSuspensionMeter.timerDate(FIRST_DUE, spread, 0, 5);
    final var middle = DefinitionSuspensionMeter.timerDate(FIRST_DUE, spread, 2, 5);
    final var last = DefinitionSuspensionMeter.timerDate(FIRST_DUE, spread, 4, 5);

    // then
    assertThat(first).isEqualTo("2026-12-10T12:00Z");
    assertThat(middle).isEqualTo("2026-12-10T12:02Z");
    assertThat(last).isEqualTo("2026-12-10T12:04Z");
  }

  @Test
  void shouldDueSingleInstanceAtFirstDueDate() {
    // when
    final var date = DefinitionSuspensionMeter.timerDate(FIRST_DUE, Duration.ofMinutes(4), 0, 1);

    // then
    assertThat(date).isEqualTo("2026-12-10T12:00Z");
  }

  @Test
  void shouldPlanFillDurationFromCountAndRate() {
    // given
    final var cfg = new DefinitionSuspenderProperties();
    cfg.setFillRate(500);

    // when / then
    assertThat(cfg.fillDuration(100_000)).isEqualTo(Duration.ofSeconds(200));
  }

  @Test
  void shouldNameEachVersionAfterItsNumber() {
    // given
    final var model = "<bpmn:process id=\"target\" isExecutable=\"true\">";

    // when
    final var version = DefinitionSuspensionMeter.versionModel(model, "target", 42);

    // then
    assertThat(version)
        .isEqualTo("<bpmn:process id=\"target\" name=\"v42\" isExecutable=\"true\">");
  }

  @Test
  void shouldRejectModelWithoutTheTargetProcess() {
    // given
    final var model = "<bpmn:process id=\"other\" isExecutable=\"true\">";

    // when / then
    assertThatThrownBy(() -> DefinitionSuspensionMeter.versionModel(model, "target", 1))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldFanOutEachInstanceByTheConfiguredCounts() {
    // when
    final var variables =
        DefinitionSuspensionMeter.instanceVariables("2099-01-01T00:00:00Z", 2, 3, 1, 4, "c1-i7");

    // then
    assertThat(variables)
        .containsEntry("timerDate", "2099-01-01T00:00:00Z")
        .containsEntry("jobs", List.of(0, 1))
        .containsEntry("subs", List.of("c1-i7-0", "c1-i7-1", "c1-i7-2"))
        .containsEntry("userTasks", List.of(0))
        .containsEntry("timers", List.of(0, 1, 2, 3));
  }

  @Test
  void shouldLabelVersionsByTheirDeploymentOrder() {
    // given
    final var versionKeys = List.of(11L, 22L);

    // when / then
    assertThat(StartEventProbe.versionLabel(versionKeys, 11L)).isEqualTo("v1");
    assertThat(StartEventProbe.versionLabel(versionKeys, 22L)).isEqualTo("v2");
    assertThat(StartEventProbe.versionLabel(versionKeys, 33L)).isEqualTo("other");
  }

  @Test
  void shouldNameEachProbeDeploymentDifferently() {
    // given
    final var model = "<bpmn:process id=\"definitionSuspendDeployProbe\" isExecutable=\"true\">";

    // when
    final var probe = DeploymentProbe.probeModel(model, "p42");

    // then
    assertThat(probe)
        .isEqualTo(
            "<bpmn:process id=\"definitionSuspendDeployProbe\" name=\"p42\" isExecutable=\"true\">");
  }
}
