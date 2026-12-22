/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients.SignedIn;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.camunda.secretstore.hashicorpvault.RejectedCredential.Check;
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
import org.slf4j.event.Level;

/**
 * Signs one store in to Vault in the background and holds the client it gets. There is one per
 * store, so each physical tenant has its own token.
 *
 * <p>{@link #start()} never blocks: a failed sign-in is retried on one daemon thread, waiting 1
 * second and doubling to about 30 seconds, each wait spread by up to 20% either way. Vault refusing
 * a sign-in (400, 401, 403) is retried at the longest wait, except an AppRole secret_id, see below.
 * Until it works, {@link #client()} reports the store unavailable.
 *
 * <p>A token Vault says is renewable is renewed after about two thirds of the TTL Vault gave, as
 * counted here, not by Vault's clock, less the time its answer took to arrive (at once if that is
 * more), and never sooner than the shortest wait after a prompt answer: for a TTL under about a
 * second and a half that is at or after its end. Whether a renewal's answer calls the token
 * renewable is not looked at. If renewing fails, or its answer holds no TTL, the store signs in
 * again as above. Until that works the old client stays published, even if its token is dead; once
 * it works, the old token lives on until its TTL. A token that is not renewable is replaced by
 * signing in again at that point; one that never expires is left alone. A renewal that answers a
 * shorter TTL than the sign-in did was cut short by the token's maximum lifetime (or the role's TTL
 * was lowered): the store then signs in again after about two thirds of what is left, as for a
 * token that is not renewable. A token given with the token method is never renewed: once it
 * expires, calls with it fail.
 *
 * <p>Every refused AppRole sign-in counts towards Vault's lockout of the role, which then refuses
 * the right secret_id too, on every node. So a refused secret_id is sent again only after 15
 * minutes, Vault's default lockout and counter reset, without any sign-in attempt by this store,
 * and a changed one only once two checks in a row saw it (see {@link RejectedCredential}). Each new
 * secret_id still counts as an attempt. That is kept per store and per node: a role shared by N
 * stores on M nodes is still tried N x M times per round, and a restart forgets it.
 *
 * <p>The credential is read on every attempt, so a file that appears late or is replaced is picked
 * up, and an environment variable never changes while the process runs. Logs hold no credential,
 * token or role, nor any part of Vault's answer: only HTTP statuses and the names of files and
 * variables. WARN when signing in starts to fail, DEBUG for each further failure, INFO when it
 * works.
 */
final class HashiCorpVaultSession implements AutoCloseable {

  static final Duration MIN_RETRY_DELAY = Duration.ofSeconds(1);
  static final Duration MAX_RETRY_DELAY = Duration.ofSeconds(30);
  static final Duration REFUSED_RETRY_DELAY = Duration.ofMinutes(15);

  private static final String ROTATE_HINT =
      "restart with a new secret_id, or use secret-id-file to rotate it";
  private static final Logger LOG = LoggerFactory.getLogger(HashiCorpVaultSession.class);

  private final HashiCorpVaultStoreConfig config;
  private final HashiCorpVaultClients clients;
  private final Function<String, @Nullable String> environment;
  private final Duration minRetryDelay;
  private final Duration maxRetryDelay;
  private final RejectedCredential rejected;
  private final String refusedRetryDelayText;
  private final ScheduledExecutorService scheduler =
      Executors.newSingleThreadScheduledExecutor(
          Thread.ofPlatform().daemon().name("secret-store-hashicorp-vault-session-").factory());
  private final AtomicReference<@Nullable Vault> current = new AtomicReference<>();

  // only touched by the scheduler thread, which also renews the token
  private Duration retryDelay;
  private boolean notRenewableLogged;
  private boolean cutShortLogged;
  private boolean signedInLogged;
  // not `failing`: that would log a failed sign-in after a renewal at DEBUG, and lose its WARN
  private boolean renewalFailed;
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
    this(config, clients, environment, minRetryDelay, maxRetryDelay, REFUSED_RETRY_DELAY);
  }

  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment,
      final Duration minRetryDelay,
      final Duration maxRetryDelay,
      final Duration refusedRetryDelay) {
    rejected = new RejectedCredential(refusedRetryDelay);
    refusedRetryDelayText =
        refusedRetryDelay.toMinutes() > 0
            ? refusedRetryDelay.toMinutes() + " minutes"
            : refusedRetryDelay.toSeconds() + " seconds";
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
   * credential too, so a refusal waits the longest (for AppRole this is only how often the file is
   * checked: the same secret_id is held back for longer, see {@link RejectedCredential}). Another
   * failure after a refusal, such as Vault going down, starts again at the shortest wait.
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

  /**
   * When to renew a token with the given TTL: after two thirds of it, spread by up to 20% either
   * way, and never sooner than {@code min}, so that a token near its end is not renewed in a loop.
   * The TTL runs in Vault from the moment it answers, so the {@code elapsed} time that the call
   * took to come back is already gone from it: it is taken off the wait, down to none at all when
   * that is what is left, as {@code min} is there to pace a loop and a slow call paces itself.
   */
  static Duration renewalDelay(
      final Duration lease, final Duration min, final double unit, final Duration elapsed) {
    final var wait = withJitter(lease.multipliedBy(2).dividedBy(3), unit);
    final var due = wait.compareTo(min) < 0 ? min : wait;
    return due.compareTo(elapsed) <= 0 ? Duration.ZERO : due.minus(elapsed);
  }

  private void attempt() {
    if (closed) {
      return;
    }
    final SignedIn signedIn;
    final var started = System.nanoTime();
    try {
      signedIn = signIn();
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
    retryDelay = minRetryDelay;
    current.set(signedIn.vault());
    if (closed) {
      // close() may have run between the check above and the set, and would not clear it again
      current.set(null);
      return;
    }
    signedIn();
    scheduleRenewal(signedIn, signedIn.lease(), started);
  }

  /**
   * Nothing is scheduled for a token that never expires, which is also what a token method is.
   *
   * @param signedIn the token and the TTL it has left as Vault last said
   * @param fullLease the TTL Vault gave at sign-in: a renewal that answers less was cut short by
   *     the token's maximum lifetime, or the role's TTL was lowered
   */
  private void scheduleRenewal(final SignedIn signedIn, final long fullLease, final long started) {
    if (signedIn.lease() <= 0) {
      return;
    }
    final var wait =
        renewalDelay(
            Duration.ofSeconds(signedIn.lease()),
            minRetryDelay,
            ThreadLocalRandom.current().nextDouble(),
            Duration.ofNanos(System.nanoTime() - started));
    if (signedIn.lease() < fullLease) {
      if (!cutShortLogged) {
        cutShortLogged = true;
        LOG.info(
            "HashiCorp Vault store for '{}': a renewal of its token answered a shorter TTL than the"
                + " sign-in, so its maximum lifetime is near or its role's TTL was lowered: it signs in"
                + " again after about two thirds of the remaining {} seconds",
            config.address(),
            signedIn.lease());
      }
      schedule(this::attempt, wait);
      return;
    }
    if (signedIn.renewable()) {
      schedule(() -> renew(signedIn.vault(), fullLease), wait);
      return;
    }
    if (!notRenewableLogged) {
      notRenewableLogged = true;
      LOG.info(
          "HashiCorp Vault store for '{}' got a token that is not renewable: it signs in again"
              + " after about two thirds of its {} seconds",
          config.address(),
          signedIn.lease());
    }
    schedule(this::attempt, wait);
  }

  private void renew(final Vault vault, final long fullLease) {
    if (closed) {
      return;
    }
    final long lease;
    final var started = System.nanoTime();
    try {
      lease = clients.renew(vault);
    } catch (final Throwable e) {
      if (closed) {
        return;
      }
      LOG.warn(
          "HashiCorp Vault store for '{}' failed to renew its token: {}. Signing in again",
          config.address(),
          reason(e));
      renewalFailed = true;
      attempt();
      if (e instanceof VirtualMachineError error) {
        throw error;
      }
      return;
    }
    LOG.debug(
        "HashiCorp Vault store for '{}' renewed its token for {} seconds", config.address(), lease);
    scheduleRenewal(new SignedIn(vault, lease, true), fullLease, started);
  }

  private void scheduleRetry() {
    schedule(this::attempt, withJitter(retryDelay, ThreadLocalRandom.current().nextDouble()));
  }

  private void schedule(final Runnable task, final Duration wait) {
    try {
      scheduler.schedule(task, wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final RejectedExecutionException e) {
      if (!closed) {
        throw e;
      }
    }
  }

  private void signedIn() {
    final var method = config.authMethod();
    final var recovered = failing || renewalFailed;
    // a store that signs in again every two thirds of a TTL would otherwise log each time
    final var level = recovered || !signedInLogged ? Level.INFO : Level.DEBUG;
    signedInLogged = true;
    failing = false;
    renewalFailed = false;
    final var after = recovered ? ", after failing to" : "";
    if (method == AuthMethod.TOKEN) {
      // a token is used as it is: it is not checked until the store first reads with it
      LOG.atLevel(level)
          .log(
              "HashiCorp Vault store for '{}' is using the token it read{}",
              config.address(),
              after);
    } else {
      LOG.atLevel(level)
          .log(
              "HashiCorp Vault store for '{}' signed in with {}{}",
              config.address(),
              method,
              after);
    }
  }

  private SignedIn signIn() {
    return switch (config.authMethod()) {
      case APPROLE -> signInWithAppRole(appRoleSecretId());
      // not held back after a refusal: Vault's lockout does not cover Kubernetes, and a refusal
      // is often fixed in Vault, with the same token
      case KUBERNETES ->
          clients.loginWithKubernetes(
              role(), credential("service account token", config.jwtPath(), null));
      // a token is used as it is: nothing to ask Vault until the store reads from it
      case TOKEN ->
          new SignedIn(
              clients.create(credential("token", config.tokenFile(), config.tokenEnv())), 0, false);
    };
  }

  /** A secret_id from an environment variable never changes while the process runs. */
  private boolean secretIdFromFile() {
    return config.secretIdFile() != null;
  }

  private String appRoleSecretId() {
    try {
      return credential("secret_id", config.secretIdFile(), config.secretIdEnv());
    } catch (final SecretStoreUnavailableException e) {
      rejected.unreadable();
      throw e;
    }
  }

  /** Signs in with AppRole, unless Vault refused this very secret_id and it should be left be. */
  private SignedIn signInWithAppRole(final String secretId) {
    final var check = rejected.check(secretId, System.nanoTime());
    if (check == Check.UNCHANGED) {
      throw new SignInRefusedException(
          "HashiCorp Vault refused the secret_id, which has not changed since: "
              + (secretIdFromFile()
                  ? "it is sent again when it changes, or after " + refusedRetryDelayText
                  : "it is sent again after " + refusedRetryDelayText + " (" + ROTATE_HINT + ")"),
          true);
    }
    if (check == Check.CHANGED) {
      // a new secret_id is on its way: if Vault refuses it too, the operator must hear of it
      refusalLogged = false;
      throw new SignInRefusedException(
          "HashiCorp Vault refused the previous secret_id, which has changed since: the new one is"
              + " sent once two checks in a row have seen it",
          true);
    }
    final SignedIn signedIn;
    try {
      signedIn = clients.loginWithAppRole(role(), secretId);
    } catch (final SignInRefusedException e) {
      rejected.refused(secretId, System.nanoTime());
      throw e;
    }
    rejected.accepted();
    return signedIn;
  }

  /** The settings rules require one for AppRole and Kubernetes. */
  private String role() {
    return Objects.requireNonNull(config.role(), "role");
  }

  private void failed(final Throwable e) {
    // only our own messages are logged: they name a file or variable, never a value, and hold no
    // part of Vault's answer; anything else is reduced to its type
    final var reason = reason(e);
    if (e instanceof SignInRefusedException refusal && refusal.heldBack()) {
      // nothing new for the operator: Vault was not asked, and its last refusal was logged
      LOG.debug(
          "HashiCorp Vault store for '{}' did not try to sign in with {}: {}",
          config.address(),
          config.authMethod(),
          reason);
      return;
    }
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
      final var retrying =
          refused && config.authMethod() == AuthMethod.APPROLE
              ? (secretIdFromFile()
                  ? "The secret_id is not sent again until it changes, or after "
                      + refusedRetryDelayText
                      + " at the earliest"
                  : "The secret_id is sent again after "
                      + refusedRetryDelayText
                      + " at the earliest ("
                      + ROTATE_HINT
                      + ")")
              : "Retrying, backing off to about " + maxRetryDelay.toSeconds() + " seconds";
      LOG.warn(
          "HashiCorp Vault store for '{}' failed to sign in with {}: {}. {}; further failures are"
              + " logged at DEBUG",
          config.address(),
          config.authMethod(),
          reason,
          retrying);
    }
  }

  /** Only our own messages are safe to log: anything else is reduced to its type. */
  private static String reason(final Throwable e) {
    return e instanceof SecretStoreUnavailableException || e instanceof SignInRefusedException
        ? Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName())
        : "unexpected " + e.getClass().getSimpleName();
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
