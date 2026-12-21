/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.github.jopenlibs.vault.Vault;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Signs one store in to Vault in the background and holds the client it gets. There is one per
 * store, so each physical tenant has its own token.
 *
 * <p>{@link #start()} never blocks: a failed sign-in is retried on one daemon thread, waiting 1
 * second and doubling to about 30 seconds, each wait spread by up to 20% either way. A sign-in
 * Vault refuses (400, 401, 403) is retried only at the longest wait, as asking again soon counts
 * towards Vault's lockout of the role (camunda/camunda#71200). Until it works, {@link #client()}
 * reports the store unavailable. Once signed in, the session stops: renewing the token and signing
 * in again are camunda/camunda#71201 and camunda/camunda#71202.
 *
 * <p>The credential is read on every attempt, so a file that appears late is picked up. Logs hold
 * no credential, token or role, nor any part of Vault's answer: only HTTP statuses and the names of
 * files and variables. WARN when signing in starts to fail, DEBUG for each further failure, INFO
 * when it works.
 */
final class HashiCorpVaultSession implements AutoCloseable {

  static final Duration MIN_RETRY_DELAY = Duration.ofSeconds(1);
  static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);

  private static final Logger LOG = LoggerFactory.getLogger(HashiCorpVaultSession.class);

  private final HashiCorpVaultStoreConfig config;
  private final HashiCorpVaultClients clients;
  private final Function<String, @Nullable String> environment;
  private final Duration minRetryDelay;
  private final Duration maxRetryDelay;
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("secret-store-hashicorp-vault-session-").factory());
  private final AtomicReference<@Nullable Vault> current = new AtomicReference<>();

  // only touched by the scheduler thread
  private Duration retryDelay;
  private boolean failing;
  private boolean refusalLogged;

  private volatile boolean closed;
  private volatile boolean refused;

  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment) {
    this(config, clients, environment, MIN_RETRY_DELAY, MAX_RETRY_DELAY);
  }

  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment,
      final Duration minRetryDelay,
      final Duration maxRetryDelay) {
    this.config = config;
    this.clients = clients;
    this.environment = environment;
    this.minRetryDelay = minRetryDelay;
    this.maxRetryDelay = maxRetryDelay;
    retryDelay = minRetryDelay;
  }

  /** Starts signing in, in the background. */
  void start() {
    scheduler.execute(this::attempt);
  }

  /**
   * @return the client holding the token this store signed in with
   * @throws SecretStoreUnavailableException if the store has not signed in yet, or is closed
   */
  Vault client() {
    // checked first: a sign-in that ends after close() publishes its client before it notices
    if (closed) {
      throw new SecretStoreUnavailableException("HashiCorp Vault store is closed");
    }
    final var vault = current.get();
    if (vault == null) {
      throw new SecretStoreUnavailableException(
          refused
              ? "HashiCorp Vault is unavailable: it refused the store's sign-in, see the log"
              : "HashiCorp Vault is unavailable: the store has not signed in yet");
    }
    return vault;
  }

  /** Stops signing in and drops the client. */
  @Override
  public void close() {
    closed = true;
    scheduler.shutdownNow();
    current.set(null);
  }

  /** The wait after a failure that came after {@code delay}: doubled, up to {@code max}. */
  static Duration nextRetryDelay(final Duration delay, final Duration max) {
    final var doubled = delay.multipliedBy(2);
    return doubled.compareTo(max) > 0 ? max : doubled;
  }

  /**
   * The wait before the next attempt. Vault refusing the credential is not a passing outage: asking
   * again soon only counts towards its lockout of the role, which would then refuse the right
   * credential too (camunda/camunda#71200), so a refusal waits the longest. Another failure after a
   * refusal, such as Vault going down, starts again at the shortest wait.
   */
  static Duration delayAfterFailure(
      final Duration delay,
      final boolean wasRefused,
      final boolean refused,
      final Duration min,
      final Duration max) {
    if (refused) {
      return max;
    }
    return wasRefused ? min : delay;
  }

  /**
   * {@code delay} spread by up to 20% either way, so that stores that failed together do not retry
   * together.
   *
   * @param unit a number in {@code [0, 1)}: 0 gives the shortest wait, 0.5 {@code delay}
   */
  static Duration withJitter(final Duration delay, final double unit) {
    return Duration.ofMillis(Math.round(delay.toMillis() * (0.8 + 0.4 * unit)));
  }

  private void attempt() {
    if (closed) {
      return;
    }
    final Vault vault;
    try {
      vault = signIn();
    } catch (final Throwable e) {
      if (closed) {
        return;
      }
      final var wasRefused = refused;
      refused = e instanceof SignInRefusedException;
      failed(e);
      retryDelay = delayAfterFailure(retryDelay, wasRefused, refused, minRetryDelay, maxRetryDelay);
      scheduleRetry();
      retryDelay = nextRetryDelay(retryDelay, maxRetryDelay);
      if (e instanceof VirtualMachineError error) {
        throw error;
      }
      return;
    }
    refused = false;
    current.set(vault);
    if (closed) {
      // close() may have run between the check above and the set, and would not clear it again
      current.set(null);
      return;
    }
    signedIn();
  }

  private void scheduleRetry() {
    final var wait = withJitter(retryDelay, ThreadLocalRandom.current().nextDouble());
    try {
      scheduler.schedule(this::attempt, wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final RejectedExecutionException e) {
      if (!closed) {
        throw e;
      }
    }
  }

  private void signedIn() {
    final var method = config.authMethod();
    final var recovered = failing ? ", after failing to" : "";
    failing = false;
    if (method == AuthMethod.TOKEN) {
      // a token is used as it is: it is not checked until the store first reads with it
      LOG.info(
          "HashiCorp Vault store for '{}' is using the token it read{}",
          config.address(),
          recovered);
    } else {
      LOG.info(
          "HashiCorp Vault store for '{}' signed in with {}{}",
          config.address(),
          method,
          recovered);
    }
  }

  private Vault signIn() {
    return switch (config.authMethod()) {
      case APPROLE -> {
        final var secretId = credential("secret_id", config.secretIdFile(), config.secretIdEnv());
        yield clients.loginWithAppRole(role(), secretId);
      }
      case KUBERNETES ->
          clients.loginWithKubernetes(
              role(), credential("service account token", config.jwtPath(), null));
      // a token is used as it is: nothing to ask Vault until the store reads from it
      case TOKEN -> clients.create(credential("token", config.tokenFile(), config.tokenEnv()));
    };
  }

  /** The settings rules require one for AppRole and Kubernetes. */
  private String role() {
    return Objects.requireNonNull(config.role(), "role");
  }

  private void failed(final Throwable e) {
    // only our own messages are logged: they name a file or variable, never a value, and hold no
    // part of Vault's answer; anything else is reduced to its type
    final var reason =
        e instanceof SecretStoreUnavailableException || e instanceof SignInRefusedException
            ? e.getMessage()
            : "unexpected " + e.getClass().getSimpleName();
    // a refusal that follows an outage is news the operator must act on: log it too, once
    final var newRefusal = refused && !refusalLogged;
    refusalLogged = refused;
    if (failing && !newRefusal) {
      LOG.debug(
          "HashiCorp Vault store for '{}' failed to sign in with {} again: {}",
          config.address(),
          config.authMethod(),
          reason);
    } else {
      failing = true;
      LOG.warn(
          "HashiCorp Vault store for '{}' failed to sign in with {}: {}. Retrying, backing off to"
              + " about {} seconds between attempts; further failures are logged at DEBUG",
          config.address(),
          config.authMethod(),
          reason,
          maxRetryDelay.toSeconds());
    }
  }

  private String credential(
      final String what, final @Nullable String file, final @Nullable String variable) {
    final String value;
    if (file != null) {
      try {
        value = Files.readString(Path.of(file)).strip();
      } catch (final IOException | RuntimeException e) {
        // no cause: only the file's name, which the operator configured, is of use
        throw new SecretStoreUnavailableException(
            "HashiCorp Vault is unavailable: cannot read the "
                + what
                + " from file '"
                + file
                + "'");
      }
      if (value.isEmpty()) {
        throw new SecretStoreUnavailableException(
            "HashiCorp Vault is unavailable: the " + what + " file '" + file + "' is empty");
      }
    } else if (variable != null) {
      final var fromEnvironment = environment.apply(variable);
      value = fromEnvironment == null ? "" : fromEnvironment.strip();
      if (value.isEmpty()) {
        throw new SecretStoreUnavailableException(
            "HashiCorp Vault is unavailable: the "
                + what
                + " environment variable '"
                + variable
                + "' is not set");
      }
    } else {
      throw new IllegalStateException("No source for the " + what);
    }
    return value;
  }
}
