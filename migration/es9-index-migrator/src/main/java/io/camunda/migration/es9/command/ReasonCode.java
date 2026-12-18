/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9.command;

import org.jspecify.annotations.NullMarked;

/**
 * The machine-readable start of a reason that a {@link ModeResult} or a HOLD carries, written as
 * {@code <code>: <detail>}.
 */
@NullMarked
public enum ReasonCode {
  HOLD_UNRESOLVED("hold_unresolved"),
  BLOCKED_PREFLIGHT("blocked_preflight"),
  UNKNOWN_INDEX("unknown_index"),
  CLOSED_INDEX("closed_index"),
  TEMPORARY_NAME_TOO_LONG("temporary_name_too_long"),
  SHARD_BUDGET_EXCEEDED("shard_budget_exceeded"),
  UNRECOVERABLE_SWAP("unrecoverable_swap"),
  SWAP_CONFLICT("swap_conflict"),
  FRESH_NONEMPTY_INDEX("fresh_nonempty_index"),
  COPY_NOT_VERIFIED("copy_not_verified"),
  QUIESCENCE_TIMEOUT("quiescence_timeout"),
  ILM_NOT_STOPPED("ilm_not_stopped"),
  ILM_NOT_STARTED("ilm_not_started"),
  SYSTEM_FEATURES_ERROR("system_features_error"),
  SYSTEM_FEATURES_TIMEOUT("system_features_timeout"),
  LEFTOVER_STATE("leftover_state"),
  SUPERSEDED("superseded");

  private final String code;

  ReasonCode(final String code) {
    this.code = code;
  }

  public String code() {
    return code;
  }

  /** The reason as it is reported: the code, then what went wrong. */
  public String with(final String detail) {
    return code + ": " + detail;
  }
}
