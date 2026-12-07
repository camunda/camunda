/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.util.retry;

import io.camunda.zeebe.util.CheckedRunnable;
import io.camunda.zeebe.util.ExponentialBackoffRetryDelay;
import io.camunda.zeebe.util.RetryDelayStrategy;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import org.agrona.LangUtil;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class RetryDecorator {

  private static final Logger LOG = LoggerFactory.getLogger(RetryDecorator.class);
  private static final Sleeper THREAD_SLEEPER = Thread::sleep;

  private final RetryConfiguration retryConfiguration;
  private final Predicate<Throwable> retryOnExceptionPredicate;
  private final Sleeper sleeper;

  public RetryDecorator(
      final RetryConfiguration retryConfiguration,
      final Predicate<Throwable> retryOnExceptionPredicate) {
    this(retryConfiguration, retryOnExceptionPredicate, THREAD_SLEEPER);
  }

  RetryDecorator(
      final RetryConfiguration retryConfiguration,
      final Predicate<Throwable> retryOnExceptionPredicate,
      final Sleeper sleeper) {
    this.retryConfiguration = Objects.requireNonNull(retryConfiguration, "retryConfiguration");
    this.retryOnExceptionPredicate =
        Objects.requireNonNull(retryOnExceptionPredicate, "retryOnExceptionPredicate");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
  }

  public RetryDecorator(final RetryConfiguration retryConfiguration) {
    this(retryConfiguration, e -> true);
  }

  public RetryDecorator() {
    this(new RetryConfiguration());
  }

  public RetryDecorator withRetryOnException(final Predicate<Throwable> retryOnExceptionPredicate) {
    return new RetryDecorator(retryConfiguration, retryOnExceptionPredicate, sleeper);
  }

  public RetryDecorator withRetryOnExceptions(
      final Class<? extends Throwable>... exceptionClasses) {
    return new RetryDecorator(
        retryConfiguration,
        e -> {
          for (final var exceptionClass : exceptionClasses) {
            if (exceptionClass.isAssignableFrom(e.getClass())) {
              return true;
            }
          }
          return false;
        },
        sleeper);
  }

  public <T extends @Nullable Object> T decorate(
      final String operationName, final Callable<T> callable, final Predicate<T> retryPredicate)
      throws Exception {
    final int maxAttempts = validateMaxAttempts();
    final RetryDelayStrategy delayStrategy = createDelayStrategy();

    for (int attempt = 1; ; attempt++) {
      try {
        final T result = callable.call();
        if (!retryPredicate.test(result)) {
          return result;
        }
        if (attempt >= maxAttempts) {
          LOG.error("Retry failed for '{}'", operationName);
          return result;
        }
        LOG.warn("Retrying operation for '{}': attempt {}.", operationName, attempt);
        if (!sleepBeforeRetry(delayStrategy)) {
          LOG.error("Retry failed for '{}'", operationName);
          return result;
        }
      } catch (final Exception e) {
        if (!shouldRetryAfterException(operationName, attempt, maxAttempts, delayStrategy, e)) {
          throw e;
        }
      }
    }
  }

  /**
   * Caution: This method will retry only on unchecked exceptions (extending RuntimeException).
   * Sneaky throws of checked exceptions will not be retried.
   */
  public void decorate(final String operationName, final Runnable runnable) {
    final int maxAttempts = validateMaxAttempts();
    final RetryDelayStrategy delayStrategy = createDelayStrategy();

    for (int attempt = 1; ; attempt++) {
      try {
        runnable.run();
        return;
      } catch (final RuntimeException e) {
        if (!shouldRetryAfterException(operationName, attempt, maxAttempts, delayStrategy, e)) {
          throw e;
        }
      }
    }
  }

  public void decorateCheckedRunnable(final String operationName, final CheckedRunnable runnable) {
    try {
      decorate(operationName, CheckedRunnable.toCallable(runnable), ignored -> false);
    } catch (final Exception e) {
      LangUtil.rethrowUnchecked(e);
    }
  }

  private boolean shouldRetryAfterException(
      final String operationName,
      final int attempt,
      final int maxAttempts,
      final RetryDelayStrategy delayStrategy,
      final Exception exception) {
    if (!retryOnExceptionPredicate.test(exception)) {
      return false;
    }
    if (attempt >= maxAttempts) {
      LOG.error("Retry failed for '{}': {}", operationName, exception.getMessage());
      return false;
    }
    LOG.warn(
        "Retrying operation for '{}': attempt {}. Message: {}.",
        operationName,
        attempt,
        exception.getMessage());
    LOG.debug("Stacktrace:", exception);
    if (!sleepBeforeRetry(delayStrategy)) {
      LOG.error("Retry failed for '{}': {}", operationName, exception.getMessage());
      return false;
    }
    return true;
  }

  private int validateMaxAttempts() {
    final int maxAttempts = retryConfiguration.getMaxRetries();
    if (maxAttempts < 1) {
      throw new IllegalArgumentException(
          "maxRetries must be greater than or equal to 1, but was " + maxAttempts);
    }
    return maxAttempts;
  }

  private RetryDelayStrategy createDelayStrategy() {
    final Duration minDelay = retryConfiguration.getMinRetryDelay();
    final Duration maxDelay = retryConfiguration.getMaxRetryDelay();
    final double multiplier = retryConfiguration.getRetryDelayMultiplier();

    if (minDelay.isNegative()) {
      throw new IllegalArgumentException("minRetryDelay must not be negative, but was " + minDelay);
    }
    if (maxDelay.isNegative()) {
      throw new IllegalArgumentException("maxRetryDelay must not be negative, but was " + maxDelay);
    }
    if (minDelay.compareTo(maxDelay) > 0) {
      throw new IllegalArgumentException(
          "minRetryDelay (" + minDelay + ") must be <= maxRetryDelay (" + maxDelay + ")");
    }
    if (Double.isNaN(multiplier) || Double.isInfinite(multiplier) || multiplier < 1.0) {
      throw new IllegalArgumentException(
          "retryDelayMultiplier must be >= 1.0, but was " + multiplier);
    }
    if (multiplier == 1.0) {
      return new ConstantRetryDelay(minDelay);
    }
    return new ExponentialBackoffRetryDelay(maxDelay, minDelay, multiplier);
  }

  private boolean sleepBeforeRetry(final RetryDelayStrategy delayStrategy) {
    final Duration delay = delayStrategy.nextDelay();
    if (delay.isNegative() || delay.isZero()) {
      return true;
    }
    try {
      sleeper.sleep(delay);
      return true;
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration delay) throws InterruptedException;
  }

  private record ConstantRetryDelay(Duration delay) implements RetryDelayStrategy {

    @Override
    public Duration nextDelay() {
      return delay;
    }

    @Override
    public void reset() {}
  }
}
