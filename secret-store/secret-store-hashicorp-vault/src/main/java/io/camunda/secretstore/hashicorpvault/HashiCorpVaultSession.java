/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients.Context;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients.SignedIn;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.camunda.secretstore.hashicorpvault.RejectedCredential.Check;
import io.github.jopenlibs.vault.Vault;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.response.LogicalResponse;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.DoubleSupplier;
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
 * token that is not renewable. A token given with the token method is never renewed.
 *
 * <p>A read that Vault answers with 403 goes through {@link #call}, which asks Vault with {@code
 * auth/token/lookup-self} whether the token is still accepted. If so, the 403 is a denial and
 * reaches the caller; no sign-in follows. If not (an answer of 403 is also what a token whose
 * policy lacks lookup-self gets), the store signs in again, or for the token method reads the token
 * again if the file or variable holds another one, and retries once. Every sign-in runs on the
 * session thread, and a request for one is checked there against the state it finds, in this order:
 * another request already replaced the client (use it, so concurrent 403s cause one sign-in); a
 * sign-in is backing off (no sign-in is hurried, and the caller is told the store is unavailable);
 * for AppRole and Kubernetes, the client signed in less than the longest retry wait (30 s) ago (not
 * replaced, the 403 is passed on). A sign-in that does not give a new token is unavailable too. A
 * renewal that fails, or a sign-in due because a token is ending, does not sign in while one is
 * backing off.
 *
 * <p>Every refused AppRole sign-in counts towards Vault's lockout of the role, which then refuses
 * the right secret_id too, on every node. So a refused secret_id is sent again only after 15
 * minutes, Vault's default lockout and counter reset, without any sign-in attempt by this store,
 * and a changed one only once two checks in a row saw it (see {@link RejectedCredential}). Each new
 * secret_id still counts as an attempt. That is kept per store and per node: a role shared by N
 * stores on M nodes is still tried N x M times per round, and a restart forgets it.
 *
 * <p>{@link #close()} revokes the token in use with {@code auth/token/revoke-self}, except one
 * given with the token method, which the store did not create. That is best effort, bounded by the
 * call timeout, and a failure is only logged at DEBUG. A token is left to its TTL if it is a batch
 * token, came from a sign-in under way at close, was replaced by a later sign-in, or the closing
 * thread was interrupted.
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
  private static final String CLOSED = "HashiCorp Vault store is closed";
  private static final String NOT_ACCEPTED =
      "HashiCorp Vault is unavailable: the token is no longer accepted (revoked, ended, or its"
          + " policy lacks auth/token/lookup-self)";
  private static final Logger LOG = LoggerFactory.getLogger(HashiCorpVaultSession.class);

  private final HashiCorpVaultStoreConfig config;
  private final HashiCorpVaultClients clients;
  private final Function<String, @Nullable String> environment;
  private final Duration minRetryDelay;
  private final Duration maxRetryDelay;
  private final DoubleSupplier jitter;
  private final RejectedCredential rejected;
  private final String refusedRetryDelayText;
  private final String store;
  private final HashiCorpVaultMetrics metrics;
  private final ScheduledThreadPoolExecutor scheduler;
  private final AtomicReference<@Nullable Vault> current = new AtomicReference<>();
  private final Set<CompletableFuture<Vault>> requests = ConcurrentHashMap.newKeySet();
  // how the first attempt to sign in ended, once the session has logged it: true if it worked
  private final CompletableFuture<Boolean> firstSignIn = new CompletableFuture<>();

  // only touched by the scheduler thread, which also renews the token
  private @Nullable ScheduledFuture<?> renewalTask;
  private @Nullable ScheduledFuture<?> retryTask;
  private boolean retryPending;
  // the token the token method built its client from, to tell whether the file has a new one
  private @Nullable String tokenInUse;
  private long signedInAt;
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
    this(
        config,
        clients,
        environment,
        minRetryDelay,
        maxRetryDelay,
        refusedRetryDelay,
        () -> ThreadLocalRandom.current().nextDouble(),
        StoreIdentity.DEFAULT,
        HashiCorpVaultMetrics.unpublished());
  }

  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment,
      final StoreIdentity identity,
      final HashiCorpVaultMetrics metrics) {
    this(
        config,
        clients,
        environment,
        MIN_RETRY_DELAY,
        MAX_RETRY_DELAY,
        REFUSED_RETRY_DELAY,
        () -> ThreadLocalRandom.current().nextDouble(),
        identity,
        metrics);
  }

  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment,
      final Duration minRetryDelay,
      final Duration maxRetryDelay,
      final Duration refusedRetryDelay,
      final DoubleSupplier jitter) {
    this(
        config,
        clients,
        environment,
        minRetryDelay,
        maxRetryDelay,
        refusedRetryDelay,
        jitter,
        StoreIdentity.DEFAULT,
        HashiCorpVaultMetrics.unpublished());
  }

  /**
   * @param jitter a number in {@code [0, 1)} for each wait that is spread, see {@link #withJitter}:
   *     0.5 gives the wait as it is, which a test needs to know when a task is due
   * @param identity the store and physical tenant, named in the log lines and the thread's name
   * @param metrics where the session counts what it does
   */
  HashiCorpVaultSession(
      final HashiCorpVaultStoreConfig config,
      final HashiCorpVaultClients clients,
      final Function<String, @Nullable String> environment,
      final Duration minRetryDelay,
      final Duration maxRetryDelay,
      final Duration refusedRetryDelay,
      final DoubleSupplier jitter,
      final StoreIdentity identity,
      final HashiCorpVaultMetrics metrics) {
    this.jitter = jitter;
    this.metrics = metrics;
    store = identity.describe(config.address());
    scheduler = newScheduler(identity);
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

  /**
   * Waits for the first attempt to sign in to end, which the session has logged by then.
   *
   * @return whether the attempt worked, or {@code null} if it has not ended in time. A token method
   *     counts as signed in once it has read its token, and a closed session as not signed in
   */
  @Nullable Boolean awaitFirstSignIn(final Duration timeout) throws InterruptedException {
    try {
      return firstSignIn.get(TimeUnit.NANOSECONDS.convert(timeout), TimeUnit.NANOSECONDS);
    } catch (final TimeoutException e) {
      return null;
    } catch (final ExecutionException e) {
      // never completed exceptionally
      throw new IllegalStateException(e);
    }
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
      throw new SecretStoreUnavailableException(CLOSED);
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

  /**
   * Stops signing in, releases the callers that wait for a sign-in, and revokes the token the store
   * signed in with, except one given with the token method. Revoking is best effort: it is bounded
   * by the call timeout, and what fails is only logged at DEBUG. Closing again does nothing.
   */
  @Override
  public void close() {
    closed = true;
    metrics.close();
    firstSignIn.complete(false);
    scheduler.shutdownNow();
    // a request still queued was dropped by shutdownNow: its caller must not wait for it
    for (final var request : requests) {
      request.completeExceptionally(new SecretStoreUnavailableException(CLOSED));
    }
    // taken, not read: a second or concurrent close finds nothing and revokes nothing
    final var vault = current.getAndSet(null);
    if (vault != null && config.authMethod() != AuthMethod.TOKEN) {
      revoke(vault);
    }
  }

  private void revoke(final Vault vault) {
    try {
      clients.revokeSelf(vault);
      LOG.debug("{} revoked its token", store);
    } catch (final VaultException e) {
      LOG.debug("{} could not revoke its token: {}", store, clients.describe(Context.REVOKE, e));
    } catch (final RuntimeException e) {
      // the call timeout, an interrupted caller or closed clients: close goes on, as for Vault's no
      LOG.debug("{} could not revoke its token: {}", store, reason(e));
    }
  }

  /**
   * Runs a read with the current client. If Vault answers 403 the store asks Vault, with {@code
   * auth/token/lookup-self}, whether it still accepts the token. If it does the 403 is a denial and
   * is passed on as it is. If not, the store signs in again, under the rules in the class Javadoc,
   * and the read is run once more; a second 403 is passed on as it is. The driver returns a 4xx
   * answer of a read as a response and throws for the rest, so both are looked at. The caller
   * classifies what it gets and must not log or wrap a {@link VaultException}: the driver's message
   * embeds Vault's answer.
   *
   * <p>The caller stops waiting after at most five call timeouts and a second (two reads, the
   * check, and a wait of two for the sign-in), and the call is then abandoned, not aborted.
   *
   * @param what what the read does, for the failure message, e.g. {@code "read a secret"}
   * @throws VaultException what the read throws after the retry, or when it is not a 403, or the
   *     403 of a token Vault still accepts, or of a client (AppRole, Kubernetes) signed in less
   *     than 30 seconds ago
   * @throws SecretStoreUnavailableException if the store has not signed in yet or is closed, or the
   *     token cannot be checked, or is no longer accepted and there is no new one
   */
  LogicalResponse call(final String what, final VaultRead read) throws VaultException {
    final var vault = client();
    Denied denied;
    try {
      final var response = clients.bounded(what, () -> read.run(vault));
      if (response.getRestResponse().getStatus() != 403) {
        return response;
      }
      denied = new Denied(null, response);
    } catch (final VaultException e) {
      if (e.getHttpStatusCode() != 403) {
        throw e;
      }
      denied = new Denied(e, null);
    }
    final var next = clientAfterDenial(vault);
    if (next == vault) {
      return denied.passOn();
    }
    return clients.bounded(what, () -> read.run(next));
  }

  /**
   * What to read with after Vault refused {@code failed} with 403: {@code failed} itself if the 403
   * is a denial and the token is fine, another client if the token is no longer accepted.
   */
  private Vault clientAfterDenial(final Vault failed) {
    // a renewal or another read replaced it while this read was on its way
    final var latest = client();
    if (latest != failed) {
      return latest;
    }
    final boolean accepted;
    try {
      accepted = tokenAccepted(failed);
    } catch (final SecretStoreUnavailableException e) {
      final var replaced = current.get();
      if (!closed && replaced != null && replaced != failed) {
        return replaced;
      }
      throw e;
    }
    if (!accepted) {
      return signInAgain(failed);
    }
    // a renewal may have signed in while the check was on its way: it may be allowed to read
    final var replaced = current.get();
    return !closed && replaced != null ? replaced : failed;
  }

  /**
   * Asks Vault whether it still accepts the token of {@code vault}. A 403 does not say the token is
   * dead: a token whose policy lacks {@code auth/token/lookup-self} answers it too, which is why
   * the caller goes on to rules that do not depend on it. The driver's message is not used, it
   * embeds Vault's answer.
   *
   * @return {@code false} if Vault answers 403
   * @throws SecretStoreUnavailableException if it answers anything else, nothing usable, or not in
   *     time
   */
  private boolean tokenAccepted(final Vault vault) {
    try {
      clients.lookupSelf(vault);
      return true;
    } catch (final VaultException e) {
      if (e.getHttpStatusCode() == 403) {
        return false;
      }
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: could not check the token with auth/token/lookup-self: "
              + clients.describe(Context.LOOKUP, e));
    }
  }

  /**
   * Asks the session thread for a client other than {@code failed}, which Vault no longer accepts.
   *
   * @return the client to retry with, or {@code failed} itself if it is too new to be replaced
   */
  private Vault signInAgain(final Vault failed) {
    final var request = new CompletableFuture<Vault>();
    // added before it is submitted, or a close in between would not see it
    requests.add(request);
    try {
      try {
        scheduler.execute(() -> answer(request, failed));
      } catch (final RejectedExecutionException e) {
        throw new SecretStoreUnavailableException(CLOSED, e);
      }
      return request.get(waitForSignIn(config.callTimeout()), TimeUnit.NANOSECONDS);
    } catch (final TimeoutException e) {
      request.cancel(false);
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: the store did not sign in again in time", e);
    } catch (final InterruptedException e) {
      request.cancel(false);
      Thread.currentThread().interrupt();
      throw new SecretStoreUnavailableException(
          "Interrupted while waiting for HashiCorp Vault to sign in again", e);
    } catch (final ExecutionException e) {
      if (e.getCause() instanceof final SecretStoreUnavailableException unavailable) {
        throw unavailable;
      }
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: cannot sign in again", e.getCause());
    } finally {
      requests.remove(request);
    }
  }

  /**
   * How long a caller waits for a sign-in: two call timeouts, as the session thread may be at the
   * end of a renewal that failed (one) and then does the sign-in (two), and a second more. A huge
   * timeout saturates, as in {@link CallTimeout}, instead of overflowing.
   */
  static long waitForSignIn(final Duration callTimeout) {
    final var grace = TimeUnit.SECONDS.toNanos(1);
    // convert, not toNanos: a huge timeout saturates instead of throwing
    final var timeout = TimeUnit.NANOSECONDS.convert(callTimeout);
    return timeout > (Long.MAX_VALUE - grace) / 2 ? Long.MAX_VALUE : 2 * timeout + grace;
  }

  /** On the session thread: answers a request for a sign-in after a 403 of {@code failed}. */
  private void answer(final CompletableFuture<Vault> request, final Vault failed) {
    // done: its caller gave up before it ran. One that gives up while the sign-in runs lets it
    // finish, and the next caller gets the new client
    if (request.isDone()) {
      return;
    }
    try {
      request.complete(signInAgainFor(failed));
    } catch (final Throwable e) {
      request.completeExceptionally(e);
    }
  }

  private Vault signInAgainFor(final Vault failed) {
    final var vault = current.get();
    // current is only null once the store is closed: a caller got its client from it
    if (closed || vault == null) {
      throw new SecretStoreUnavailableException(CLOSED);
    }
    if (vault != failed) {
      // another request got there first, or a renewal failed and signed in
      return vault;
    }
    // before the quiet time: a sign-in that is failing is no reason to pass on a denial
    if (retryPending) {
      throw new SecretStoreUnavailableException(
          NOT_ACCEPTED + " and the store could not sign in again, see the log");
    }
    final var method = config.authMethod();
    if (method == AuthMethod.TOKEN) {
      return reloadToken();
    }
    if (System.nanoTime() - signedInAt < maxRetryDelay.toNanos()) {
      // lookup-self may be refused for a token that is fine, and a sign-in costs a token and a use
      // of the secret_id: a client this new is not replaced because of a 403
      return failed;
    }
    attempt();
    if (closed) {
      throw new SecretStoreUnavailableException(CLOSED);
    }
    final var after = current.get();
    if (after != null && after != failed) {
      return after;
    }
    throw new SecretStoreUnavailableException(
        NOT_ACCEPTED + " and the store could not sign in again, see the log");
  }

  /**
   * The token method: a new token is used once the file or variable holds one, which for a variable
   * never happens. The token is read once, and a client built from that.
   */
  private Vault reloadToken() {
    final String token;
    try {
      token = credential("token", config.tokenFile(), config.tokenEnv());
      if (token.equals(tokenInUse)) {
        throw new SecretStoreUnavailableException(NOT_ACCEPTED + " and it has not changed");
      }
    } catch (final SecretStoreUnavailableException e) {
      // a token that cannot be replaced is a failed sign-in, or a revoked token would never alert
      metrics.signInFailed();
      throw e;
    }
    final var client = clients.create(token);
    tokenInUse = token;
    publish(new SignedIn(client, 0, false), System.nanoTime());
    final var after = current.get();
    if (closed || after == null) {
      throw new SecretStoreUnavailableException(CLOSED);
    }
    return after;
  }

  /**
   * One thread, and cancelled tasks leave the queue at once: each sign-in cancels the renewal of
   * the token before it, which would otherwise stay queued until its original time, an hour or more
   * away.
   */
  static ScheduledThreadPoolExecutor newScheduler(final StoreIdentity identity) {
    final var executor =
        new ScheduledThreadPoolExecutor(
            1,
            Thread.ofPlatform()
                .daemon()
                .name("secret-store-hashicorp-vault-session-" + identity.threadSuffix())
                .factory());
    executor.setRemoveOnCancelPolicy(true);
    return executor;
  }

  /**
   * How many tasks wait in the scheduler: a renewal or a retry, not the ones that were cancelled.
   */
  int scheduledTasks() {
    return scheduler.getQueue().size();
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
      firstSignIn.complete(false);
      retryPending = true;
      retryDelay = delayAfterFailure(retryDelay, wasRefused, refused, minRetryDelay, maxRetryDelay);
      scheduleRetry();
      retryDelay = nextRetryDelay(retryDelay, maxRetryDelay);
      if (e instanceof VirtualMachineError error) {
        throw error;
      }
      return;
    }
    publish(signedIn, started);
  }

  /** On the session thread: the client of a sign-in that worked, and what follows from it. */
  private void publish(final SignedIn signedIn, final long started) {
    refused = false;
    retryDelay = minRetryDelay;
    // before the client is visible: whoever sees the store signed in reads this token's lease. A
    // token that does not expire replaces the lease of an older one
    metrics.tokenLeased(started, signedIn.lease());
    current.set(signedIn.vault());
    if (closed) {
      // close() may have run between the check above and the set, and would not clear it again
      current.set(null);
      return;
    }
    // what was pending belonged to the old token or to a failure that is over
    retryPending = false;
    signedInAt = System.nanoTime();
    cancel(retryTask);
    cancel(renewalTask);
    signedIn();
    firstSignIn.complete(true);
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
            jitter.getAsDouble(),
            Duration.ofNanos(System.nanoTime() - started));
    if (signedIn.lease() < fullLease) {
      if (!cutShortLogged) {
        cutShortLogged = true;
        LOG.info(
            "{}: a renewal of its token answered a shorter TTL than the"
                + " sign-in, so its maximum lifetime is near or its role's TTL was lowered: it signs in"
                + " again after about two thirds of the remaining {} seconds",
            store,
            signedIn.lease());
      }
      renewalTask = schedule(this::signInDue, wait);
      return;
    }
    if (signedIn.renewable()) {
      renewalTask = schedule(() -> renew(signedIn.vault(), fullLease), wait);
      return;
    }
    if (!notRenewableLogged) {
      notRenewableLogged = true;
      LOG.info(
          "{} got a token that is not renewable: it signs in again"
              + " after about two thirds of its {} seconds",
          store,
          signedIn.lease());
    }
    renewalTask = schedule(this::signInDue, wait);
  }

  /** A sign-in that is due because the token is ending, unless one is already backing off. */
  private void signInDue() {
    if (!retryPending) {
      attempt();
    }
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
      // a sign-in that is backing off owns the next attempt: signing in here would skip its wait
      final var next = retryPending ? "A sign-in is already backing off" : "Signing in again";
      LOG.warn("{} failed to renew its token: {}. {}", store, reason(e), next);
      metrics.renewalFailed();
      renewalFailed = true;
      if (!retryPending) {
        attempt();
      }
      if (e instanceof VirtualMachineError error) {
        throw error;
      }
      return;
    }
    LOG.debug("{} renewed its token for {} seconds", store, lease);
    metrics.tokenLeased(started, lease);
    scheduleRenewal(new SignedIn(vault, lease, true), fullLease, started);
  }

  private void scheduleRetry() {
    cancel(retryTask);
    retryTask = schedule(this::attempt, withJitter(retryDelay, jitter.getAsDouble()));
  }

  private @Nullable ScheduledFuture<?> schedule(final Runnable task, final Duration wait) {
    try {
      return scheduler.schedule(task, wait.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final RejectedExecutionException e) {
      if (!closed) {
        throw e;
      }
      return null;
    }
  }

  private static void cancel(final @Nullable ScheduledFuture<?> task) {
    if (task != null) {
      task.cancel(false);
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
      LOG.atLevel(level).log("{} is using the token it read{}", store, after);
    } else {
      LOG.atLevel(level).log("{} signed in with {}{}", store, method, after);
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
      case TOKEN -> {
        final var token = credential("token", config.tokenFile(), config.tokenEnv());
        final var vault = clients.create(token);
        tokenInUse = token;
        yield new SignedIn(vault, 0, false);
      }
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
    // before the held-back return below: a retry that never reached Vault is still one that failed
    metrics.signInFailed();
    // only our own messages are logged: they name a file or variable, never a value, and hold no
    // part of Vault's answer; anything else is reduced to its type
    final var reason = reason(e);
    if (e instanceof SignInRefusedException refusal && refusal.heldBack()) {
      // nothing new for the operator: Vault was not asked, and its last refusal was logged
      LOG.debug("{} did not try to sign in with {}: {}", store, config.authMethod(), reason);
      return;
    }
    // a refusal that follows an outage is news the operator must act on: log it too, once
    final var newRefusal = refused && !refusalLogged;
    refusalLogged = refused;
    if (failing && !newRefusal) {
      LOG.debug("{} failed to sign in with {} again: {}", store, config.authMethod(), reason);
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
          "{} failed to sign in with {}: {}. {}; further failures are" + " logged at DEBUG",
          store,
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

  /** The 403 of a read, as the driver gave it: an exception or a response. */
  private record Denied(@Nullable VaultException error, @Nullable LogicalResponse response) {

    LogicalResponse passOn() throws VaultException {
      if (error != null) {
        throw error;
      }
      return Objects.requireNonNull(response);
    }
  }

  /** A read of Vault, given the client to read with. */
  @FunctionalInterface
  interface VaultRead {
    LogicalResponse run(Vault vault) throws VaultException;
  }
}
