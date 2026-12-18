/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.migration.es9;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import org.jspecify.annotations.NullMarked;
import org.springframework.boot.convert.DurationStyle;
import org.springframework.core.env.Environment;

@NullMarked
public final class MigratorSettings {

  public static final Duration DEFAULT_WAIT_SLICE = Duration.ofSeconds(20);

  /**
   * Shards that must be free below the limit: 20 for the copy of one index, and 50 for what is
   * created meanwhile, such as the dated indices of the archiver.
   */
  public static final int DEFAULT_REQUIRED_FREE_SHARDS = 70;

  /** The apps are down while it waits, so the bound is short. */
  public static final Duration DEFAULT_QUIESCENCE_TIMEOUT = Duration.ofMinutes(5);

  /** The apps are down while ILM changes its mode, so the bound is short. */
  public static final Duration DEFAULT_ILM_TIMEOUT = Duration.ofMinutes(1);

  /** A migration of the system indices is short, and the apps are down while it runs. */
  public static final Duration DEFAULT_SYSTEM_FEATURES_TIMEOUT = Duration.ofMinutes(10);

  // For the current largest index of 218 GB at the default recovery throttle of 40 MB/s is about 90
  // minutes per replica. Set it to 4 times that to account for slower recoveries and multiple
  // replicas.
  public static final Duration DEFAULT_GREEN_TIMEOUT = Duration.ofHours(6);

  private static final String VARIABLE_PREFIX = "ES9_MIGRATION";

  /** The Kubernetes Job UID, which the retry pods of one Job share. */
  public static final String JOB_UID_VARIABLE = VARIABLE_PREFIX + "_JOB_UID";

  /** Shards that must be free below the cluster limit when there is work to do. */
  public static final String REQUIRED_FREE_SHARDS_VARIABLE =
      VARIABLE_PREFIX + "_REQUIRED_FREE_SHARDS";

  /**
   * How long one wait on Elasticsearch lasts, for the reindex task and for the health of an index.
   * It must stay below {@code camunda.data.secondary-storage.elasticsearch.socket-timeout}, so that
   * one call never outlives the connection. For example {@code 20s}; a number without a unit is in
   * seconds.
   */
  public static final String WAIT_SLICE_VARIABLE = VARIABLE_PREFIX + "_WAIT_SLICE";

  /** How long an index may take to turn green after it got its replicas. For example {@code 6h}. */
  public static final String GREEN_TIMEOUT_VARIABLE = VARIABLE_PREFIX + "_GREEN_TIMEOUT";

  /**
   * How long {@code migrate} waits for running snapshots and ES tasks to end. For example {@code
   * 5m}.
   */
  public static final String QUIESCENCE_TIMEOUT_VARIABLE = VARIABLE_PREFIX + "_QUIESCENCE_TIMEOUT";

  /** How long ILM may take to reach STOPPED or RUNNING, for each. For example {@code 1m}. */
  public static final String ILM_TIMEOUT_VARIABLE = VARIABLE_PREFIX + "_ILM_TIMEOUT";

  /**
   * How long {@code migrate --group=optimize} waits for the migration of the system indices, both
   * for one that runs already and for the one it starts. For example {@code 10m}.
   */
  public static final String SYSTEM_FEATURES_TIMEOUT_VARIABLE =
      VARIABLE_PREFIX + "_SYSTEM_FEATURES_TIMEOUT";

  private final Environment environment;

  public MigratorSettings(final Environment environment) {
    this.environment = environment;
  }

  public String jobUid() {
    final var jobUid = environment.getRequiredProperty(JOB_UID_VARIABLE);
    if (jobUid.isBlank()) {
      // a shared blank UID would make every Job look like the same Job
      throw new IllegalStateException(JOB_UID_VARIABLE + " must not be blank");
    }
    return jobUid;
  }

  public int requiredFreeShards() {
    return environment.getProperty(
        REQUIRED_FREE_SHARDS_VARIABLE, Integer.class, DEFAULT_REQUIRED_FREE_SHARDS);
  }

  public Duration waitSlice() {
    return duration(WAIT_SLICE_VARIABLE, DEFAULT_WAIT_SLICE);
  }

  public Duration greenTimeout() {
    return duration(GREEN_TIMEOUT_VARIABLE, DEFAULT_GREEN_TIMEOUT);
  }

  public Duration quiescenceTimeout() {
    return duration(QUIESCENCE_TIMEOUT_VARIABLE, DEFAULT_QUIESCENCE_TIMEOUT);
  }

  public Duration ilmTimeout() {
    return duration(ILM_TIMEOUT_VARIABLE, DEFAULT_ILM_TIMEOUT);
  }

  public Duration systemFeaturesTimeout() {
    return duration(SYSTEM_FEATURES_TIMEOUT_VARIABLE, DEFAULT_SYSTEM_FEATURES_TIMEOUT);
  }

  private Duration duration(final String variable, final Duration defaultValue) {
    final var value = environment.getProperty(variable);
    if (value == null || value.isBlank()) {
      return defaultValue;
    }
    final Duration duration;
    try {
      duration = DurationStyle.detectAndParse(value.trim(), ChronoUnit.SECONDS);
    } catch (final IllegalArgumentException e) {
      throw new IllegalStateException(variable + " is not a duration: " + value, e);
    }
    if (duration.isZero() || duration.isNegative()) {
      throw new IllegalStateException(variable + " must be positive: " + value);
    }
    return duration;
  }
}
