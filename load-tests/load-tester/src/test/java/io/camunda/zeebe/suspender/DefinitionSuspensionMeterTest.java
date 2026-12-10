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
}
