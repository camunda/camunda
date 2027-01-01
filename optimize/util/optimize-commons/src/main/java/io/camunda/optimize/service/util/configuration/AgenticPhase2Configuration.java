/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.service.util.configuration;

import io.camunda.optimize.service.exceptions.OptimizeConfigurationException;
import java.util.Objects;

public class AgenticPhase2Configuration {

  /** The enrichment job's interval when the configuration has none. */
  public static final int DEFAULT_ENRICHMENT_INTERVAL_IN_SECONDS = 10;

  private Boolean enabled;
  private Integer enrichmentIntervalInSeconds;

  public AgenticPhase2Configuration() {}

  /**
   * Whether the agentic Phase 2 imports and endpoints are active.
   *
   * <p>Absent configuration reads as disabled: Phase 2 is unreleased, so a configuration mistake
   * must not switch it on for existing users.
   */
  public boolean isEnabled() {
    return Boolean.TRUE.equals(enabled);
  }

  public Boolean getEnabled() {
    return enabled;
  }

  public void setEnabled(final Boolean enabled) {
    this.enabled = enabled;
  }

  /** How often the agent run enrichment job looks for completed runs to enrich. */
  public int getEnrichmentIntervalInSeconds() {
    return enrichmentIntervalInSeconds == null
        ? DEFAULT_ENRICHMENT_INTERVAL_IN_SECONDS
        : enrichmentIntervalInSeconds;
  }

  public void setEnrichmentIntervalInSeconds(final Integer enrichmentIntervalInSeconds) {
    this.enrichmentIntervalInSeconds = enrichmentIntervalInSeconds;
  }

  /**
   * Rejects an enrichment interval below one second: with no delay between scans, the job would
   * query the database without pause.
   */
  public void validate() {
    if (enrichmentIntervalInSeconds != null && enrichmentIntervalInSeconds < 1) {
      throw new OptimizeConfigurationException(
          "agentic.phase2.enrichmentIntervalInSeconds must be at least 1, but is "
              + enrichmentIntervalInSeconds);
    }
  }

  @Override
  public int hashCode() {
    return Objects.hash(enabled, enrichmentIntervalInSeconds);
  }

  @Override
  public boolean equals(final Object o) {
    if (this == o) {
      return true;
    }
    if (o == null || getClass() != o.getClass()) {
      return false;
    }
    final AgenticPhase2Configuration that = (AgenticPhase2Configuration) o;
    return Objects.equals(enabled, that.enabled)
        && Objects.equals(enrichmentIntervalInSeconds, that.enrichmentIntervalInSeconds);
  }

  @Override
  public String toString() {
    return "AgenticPhase2Configuration(enabled="
        + getEnabled()
        + ", enrichmentIntervalInSeconds="
        + enrichmentIntervalInSeconds
        + ")";
  }
}
