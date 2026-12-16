/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.common;

import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.util.HashSet;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Predicate;

/** Retries per-object errors only. The SDK handles failures of the request itself. */
public final class DeleteRetry {
  public static final DeleteRetry DEFAULT = new DeleteRetry(Thread::sleep);
  private static final int MAX_RETRIES = 3;
  private final Sleeper sleeper;

  public DeleteRetry(final Sleeper sleeper) {
    this.sleeper = sleeper;
  }

  /** Returns the last batch's failures, stopping immediately on any permanent error. */
  public <K, E> List<E> run(
      final List<K> keys,
      final Function<List<K>, List<E>> submit,
      final Predicate<E> retryable,
      final Function<E, K> failedKey) {
    var pending = keys;
    for (int attempt = 0; ; attempt++) {
      final var failures = submit.apply(pending);
      if (failures.isEmpty() || attempt == MAX_RETRIES || !failures.stream().allMatch(retryable)) {
        return failures;
      }
      final var retry = failures.stream().map(failedKey).distinct().toList();
      // Never expand the deletion scope based on keys returned by a provider.
      if (!new HashSet<>(pending).containsAll(retry)) {
        return failures;
      }
      try {
        final long delay = 100L << attempt;
        sleeper.sleep(ThreadLocalRandom.current().nextLong(delay, 2 * delay));
      } catch (final InterruptedException e) {
        Thread.currentThread().interrupt();
        final var interrupted =
            new InterruptedIOException("Interrupted backing off a batch delete");
        interrupted.initCause(e);
        throw new UncheckedIOException(interrupted);
      }
      pending = retry;
    }
  }

  @FunctionalInterface
  public interface Sleeper {
    void sleep(long millis) throws InterruptedException;
  }
}
