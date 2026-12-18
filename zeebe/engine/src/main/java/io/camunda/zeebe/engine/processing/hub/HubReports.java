/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.hub;

import io.camunda.fanout.protocol.model.ApplyReportV1;
import io.camunda.fanout.protocol.model.ApplyResult;
import io.camunda.fanout.protocol.model.LifecycleState;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.util.VersionUtil;
import java.util.Optional;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Builds the reports that partition 1 sends to Hub. The broker that sends a report is managed by
 * Hub, and names its own software version.
 */
@NullMarked
public final class HubReports {

  /** A rejection report needs a reason; the engine always gives one, so this is a fallback. */
  private static final String NO_REASON = "Rejected without a reason";

  private HubReports() {}

  /**
   * The report of a finished Hub event: applied or rejected.
   *
   * @return the report, or nothing if the event is not finished
   */
  public static Optional<ApplyReportV1> of(final HubEvent event) {
    return switch (event.status()) {
      case APPLIED -> Optional.of(report(event.seqNo(), ApplyResult.APPLIED, null));
      case REJECTED -> {
        final var reason = event.reason();
        yield Optional.of(
            report(
                event.seqNo(),
                ApplyResult.REJECTED,
                reason == null || reason.isEmpty() ? NO_REASON : reason));
      }
      case BUFFERING, APPLYING, ERROR, CANCELED -> Optional.empty();
    };
  }

  private static ApplyReportV1 report(
      final long seqNo, final ApplyResult result, final @Nullable String reason) {
    return new ApplyReportV1(
        seqNo, result, reason, LifecycleState.MANAGED, VersionUtil.getVersion());
  }
}
