/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventType;
import io.camunda.zeebe.util.VersionUtil;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;

/**
 * A handler answers a Hub event once its status is finished, with the report of that event; a
 * status that is finished without a report would fail every cycle.
 */
final class HubReportsTest {

  @ParameterizedTest
  @EnumSource(HubEventStatus.class)
  void shouldReportExactlyTheFinishedHubEvents(final HubEventStatus status) {
    // given
    final var event = new HubEvent(1L, HubEventType.POLICY_UPDATE, status, "reason");

    // when
    final var report = HubReports.of(event);

    // then
    assertThat(report.isPresent()).isEqualTo(status.isFinished());
  }

  @Test
  void shouldReportAnAppliedEventAsAppliedWithoutAReason() {
    // given
    final var event = new HubEvent(7L, HubEventType.POLICY_UPDATE, HubEventStatus.APPLIED, null);

    // when
    final var report = HubReports.of(event);

    // then
    assertThat(report)
        .contains(
            new ApplyReportV1(
                7L, ApplyResult.APPLIED, null, LifecycleState.MANAGED, VersionUtil.getVersion()));
  }

  @Test
  void shouldReportAnAppliedEventWithoutTheReasonItCarries() {
    // given
    final var event =
        new HubEvent(7L, HubEventType.POLICY_UPDATE, HubEventStatus.APPLIED, "stale reason");

    // when
    final var report = HubReports.of(event);

    // then
    assertThat(report)
        .contains(
            new ApplyReportV1(
                7L, ApplyResult.APPLIED, null, LifecycleState.MANAGED, VersionUtil.getVersion()));
  }

  @Test
  void shouldReportARejectedEventAsRejectedWithItsReason() {
    // given
    final var event =
        new HubEvent(7L, HubEventType.POLICY_UPDATE, HubEventStatus.REJECTED, "group not found");

    // when
    final var report = HubReports.of(event);

    // then
    assertThat(report)
        .contains(
            new ApplyReportV1(
                7L,
                ApplyResult.REJECTED,
                "group not found",
                LifecycleState.MANAGED,
                VersionUtil.getVersion()));
  }

  @ParameterizedTest
  @NullAndEmptySource
  void shouldGiveARejectedEventWithoutAReasonAReason(final @Nullable String reason) {
    // given
    final var event = new HubEvent(7L, HubEventType.POLICY_UPDATE, HubEventStatus.REJECTED, reason);

    // when
    final var report = HubReports.of(event);

    // then Hub needs a reason for a rejection
    assertThat(report)
        .hasValueSatisfying(
            rejected -> {
              assertThat(rejected.result()).isEqualTo(ApplyResult.REJECTED);
              assertThat(rejected.reason()).isEqualTo("Rejected without a reason");
            });
  }
}
