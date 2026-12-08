/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.retry;

import static java.util.Optional.ofNullable;

import java.time.Duration;
import org.jspecify.annotations.Nullable;

public class RetryConfiguration {

  private static final int DEFAULT_MAX_RETRIES = 3;
  private static final Duration DEFAULT_MIN_RETRY_DELAY = Duration.ofMillis(500);
  private static final Duration DEFAULT_MAX_RETRY_DELAY = Duration.ofMillis(30_000);
  private static final double DEFAULT_RETRY_DELAY_MULTIPLIER = 1.5;
  private @Nullable Integer maxRetries;
  private @Nullable Duration minRetryDelay;
  private @Nullable Duration maxRetryDelay;
  private @Nullable Double retryDelayMultiplier;

  public int getMaxRetries() {
    return ofNullable(maxRetries).orElseGet(this::defaultMaxRetries);
  }

  public void setMaxRetries(final int maxRetries) {
    this.maxRetries = maxRetries;
  }

  public Duration getMinRetryDelay() {
    return ofNullable(minRetryDelay).orElseGet(this::defaultMinRetryDelay);
  }

  public void setMinRetryDelay(final Duration minRetryDelay) {
    this.minRetryDelay = minRetryDelay;
  }

  public Duration getMaxRetryDelay() {
    return ofNullable(maxRetryDelay).orElseGet(this::defaultMaxRetryDelay);
  }

  public void setMaxRetryDelay(final Duration maxRetryDelay) {
    this.maxRetryDelay = maxRetryDelay;
  }

  public double getRetryDelayMultiplier() {
    return ofNullable(retryDelayMultiplier).orElseGet(this::defaultRetryDelayMultiplier);
  }

  public void setRetryDelayMultiplier(final double retryDelayMultiplier) {
    this.retryDelayMultiplier = retryDelayMultiplier;
  }

  protected int defaultMaxRetries() {
    return DEFAULT_MAX_RETRIES;
  }

  protected Duration defaultMinRetryDelay() {
    return DEFAULT_MIN_RETRY_DELAY;
  }

  protected Duration defaultMaxRetryDelay() {
    return DEFAULT_MAX_RETRY_DELAY;
  }

  protected double defaultRetryDelayMultiplier() {
    return DEFAULT_RETRY_DELAY_MULTIPLIER;
  }
}
