/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.policy.hub;

import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.util.VersionUtil;
import java.util.Objects;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Builds the reports that partition 1 sends to Hub. The broker that sends a report is managed by
 * Hub, and names its own software version.
 */
@NullMarked
final class HubReports {

  /** A rejection report needs a reason; the engine always gives one, so this is a fallback. */
  private static final String NO_REASON = "Rejected without a reason";

  private HubReports() {}

  static ApplyReportV1 applied(final long seqNo, final long fromVersion, final long toVersion) {
    return report(seqNo, fromVersion, toVersion, ApplyResult.APPLIED, null);
  }

  static ApplyReportV1 rejected(
      final long seqNo, final long fromVersion, final long toVersion, final String reason) {
    return report(
        seqNo, fromVersion, toVersion, ApplyResult.REJECTED, reason.isEmpty() ? NO_REASON : reason);
  }

  /**
   * The report of a finished Hub event, as partition 1 sent it once the event was committed.
   *
   * @return the report, or nothing if the event is not finished
   */
  static Optional<ApplyReportV1> of(final HubEvent event) {
    if (event.status() == HubEventStatus.APPLIED) {
      return Optional.of(applied(event.seqNo(), event.fromVersion(), event.toVersion()));
    }
    if (event.status() == HubEventStatus.REJECTED) {
      return Optional.of(
          rejected(
              event.seqNo(),
              event.fromVersion(),
              event.toVersion(),
              Objects.requireNonNullElse(event.reason(), "")));
    }
    return Optional.empty();
  }

  private static ApplyReportV1 report(
      final long seqNo,
      final long fromVersion,
      final long toVersion,
      final ApplyResult result,
      final @Nullable String reason) {
    return new ApplyReportV1(
        seqNo,
        fromVersion,
        toVersion,
        result,
        reason,
        LifecycleState.MANAGED,
        VersionUtil.getVersion());
  }
}
