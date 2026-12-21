/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.github.jopenlibs.vault.VaultException;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;

/**
 * Limits how long a caller waits for one call to Vault, reading the whole answer included. Past the
 * timeout the caller stops waiting and requests an interrupt of the call, which may take a moment
 * to end it. The driver's own timeout stops at the answer's headers, so without this a slow Vault
 * could stall the IO thread that resolution shares with the exporters (camunda/camunda#62869).
 */
final class CallTimeout {

  private static final String VAULT = "HashiCorp Vault";

  private final ExecutorService executor;
  private final Duration timeout;

  CallTimeout(final ExecutorService executor, final Duration timeout) {
    this.executor = executor;
    this.timeout = timeout;
  }

  /**
   * Runs {@code call}, rethrowing its own exception, so the caller can classify it.
   *
   * @param what what the call does, for the message, e.g. {@code "sign in"}
   * @throws VaultException what {@code call} throws
   * @throws SecretStoreUnavailableException past the call timeout, if the caller is interrupted
   *     (its interrupt is kept), or if the store is closed
   */
  <T> T call(final String what, final VaultCall<T> call) throws VaultException {
    // Future.get returns an already-completed result without checking the interrupt, so an
    // interrupted caller must be refused before the call starts, not only while it waits
    if (Thread.currentThread().isInterrupted()) {
      throw interrupted(what, null);
    }
    final Future<T> future;
    try {
      future = executor.submit(call::run);
    } catch (final RejectedExecutionException e) {
      throw new SecretStoreUnavailableException(VAULT + " store is closed: cannot " + what, e);
    }
    try {
      // convert, not toNanos: a huge timeout saturates instead of throwing after the call started
      return future.get(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS);
    } catch (final TimeoutException e) {
      future.cancel(true);
      throw new SecretStoreUnavailableException(
          VAULT + " is unavailable: it did not " + what + " within the call timeout of " + timeout,
          e);
    } catch (final InterruptedException e) {
      future.cancel(true);
      Thread.currentThread().interrupt();
      throw interrupted(what, e);
    } catch (final ExecutionException e) {
      final var cause = e.getCause();
      if (cause instanceof final VaultException vault) {
        throw vault;
      }
      if (cause instanceof final RuntimeException runtime) {
        throw runtime;
      }
      if (cause instanceof final Error error) {
        throw error;
      }
      throw new SecretStoreUnavailableException(VAULT + " is unavailable: cannot " + what, cause);
    }
  }

  private static SecretStoreUnavailableException interrupted(
      final String what, final @Nullable InterruptedException cause) {
    return new SecretStoreUnavailableException(
        "Interrupted while waiting for " + VAULT + " to " + what, cause);
  }

  /** A call to Vault that may fail with the driver's checked exception. */
  @FunctionalInterface
  interface VaultCall<T> {
    T run() throws VaultException;
  }
}
