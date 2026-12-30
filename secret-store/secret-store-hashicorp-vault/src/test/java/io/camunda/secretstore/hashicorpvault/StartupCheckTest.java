/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/** What the check says, and what it asks Vault, for each way the first sign-in can end. */
final class StartupCheckTest {

  private static final String LOOKUP = "/v1/auth/token/lookup-self";
  private static final String LOGIN = "/v1/auth/approle/login";
  private static final Duration ONE_SECOND = Duration.ofSeconds(1);
  private static final StoreIdentity IDENTITY = new StoreIdentity("the-tenant", "the-store");

  @Test
  void shouldSayOnceThatVaultAcceptsTheTokenAndAskVaultOnceMore() throws Exception {
    // given: a Vault that signs in and accepts the token
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {

      // when
      try (final var store = built(vault, appRole(vault))) {
        store.check();

        // then: one line, and the one call the check itself makes after the sign-in
        assertThat(log.messagesAt(Level.INFO))
            .singleElement()
            .asString()
            .contains(
                "store 'the-store' of physical tenant 'the-tenant'",
                "can reach Vault, and Vault accepts its token");
        assertThat(log.messagesAt(Level.WARN)).isEmpty();
        assertThat(paths(vault)).containsExactly(LOGIN, LOOKUP);
      }
    }
  }

  @Test
  void shouldCheckTheTokenOfTheTokenMethodWithoutSigningIn() throws Exception {
    // given: a token that Vault accepts
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = null;
      config.tokenEnv = "TOKEN";

      // when
      try (final var store = built(vault, config, Map.of("TOKEN", "the-token"))) {
        store.check();

        // then: the token is what is asked about, as nothing else has used it yet
        assertThat(log.messagesAt(Level.INFO)).singleElement();
        assertThat(paths(vault)).containsExactly(LOOKUP);
        assertThat(vault.requests().getFirst().header("X-vault-token"))
            .containsExactly("the-token");
      }
    }
  }

  @Test
  void shouldWarnWhyWhenVaultDoesNotAcceptTheToken() throws Exception {
    // given: a Vault that signs in, but refuses the token it issued
    try (final var vault = StubVault.http().answeringLookupFor("signed-in-token", 403);
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {

      // when
      try (final var store = built(vault, appRole(vault))) {
        store.check();

        // then: one WARN, which says what to look at, and no INFO
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains(
                "store 'the-store' of physical tenant 'the-tenant'",
                "cannot use its token",
                "HTTP 403",
                "The cluster starts anyway");
        assertThat(log.messagesAt(Level.INFO)).isEmpty();

        // and the check is no sign-in failure, nor a renewal failure
        assertThat(store.registry().find("camunda.secret.store.signin.failures").counter().count())
            .isZero();
        assertThat(
                store
                    .registry()
                    .find("camunda.secret.store.token.renewal.failures")
                    .counter()
                    .count())
            .isZero();
      }
    }
  }

  @Test
  void shouldSayThatVaultMayBeSealedWhenItAnswers503() throws Exception {
    // given
    try (final var vault =
            StubVault.http().answeringNextFor(LOOKUP, 503, "{\"errors\":[\"canary-answer\"]}");
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {

      // when
      try (final var store = built(vault, appRole(vault))) {
        store.check();

        // then: the cause as the store describes it, and nothing Vault answered
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains(HashiCorpVaultClients.SEALED_OR_NOT_READY);
        assertThat(log.containsInMessagesOrThrowables("canary-answer")).isFalse();
      }
    }
  }

  @Test
  void shouldWarnAndReturnWithinTheCallTimeoutWhenVaultDoesNotAnswerTheCheck() throws Exception {
    // given: a Vault that signs in and then holds the check's call for longer than the timeout
    try (final var vault = StubVault.http().delayingAnswers(LOOKUP, Duration.ofSeconds(8));
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {
      final var config = appRole(vault);
      config.callTimeout = ONE_SECOND;

      // when
      try (final var store = built(vault, config)) {
        final var started = System.nanoTime();
        store.check();

        // then
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        // the driver's read timeout and the call's own are the same second: either one ends it
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains("The cluster starts anyway")
            .satisfiesAnyOf(
                line -> assertThat(line).contains("no answer within the call timeout"),
                line ->
                    assertThat(line).contains("did not check the token within the call timeout"));
      }
    }
  }

  @Test
  void shouldNotRepeatAFailedSignInAndNotCallVaultAgain() throws Exception {
    // given: a Vault that refuses every sign-in
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var checkLog = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {

      // when
      try (final var store = built(vault, appRole(vault))) {
        store.check();

        // then: the session's WARN is the one, the check adds no line above DEBUG
        assertThat(checkLog.messagesAt(Level.WARN)).isEmpty();
        assertThat(checkLog.messagesAt(Level.INFO)).isEmpty();
        assertThat(paths(vault)).doesNotContain(LOOKUP);
      }
    }
  }

  @Test
  void shouldNotReturnBeforeTheSessionHasLoggedWhyTheSignInFailed() throws Exception {
    // given: a Vault that refuses every sign-in, and a log that holds the session's WARN back,
    // which a check that returned as soon as the sign-in ended would not wait for
    final var warnReached = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var holding = holdingWarnings(warnReached, release);
    final var sessionLog = (Logger) LogManager.getLogger(HashiCorpVaultSession.class);
    final var levelBefore = sessionLog.getLevel();
    holding.start();
    sessionLog.addAppender(holding);
    sessionLog.setLevel(Level.WARN);
    final var executor = Executors.newSingleThreadExecutor();
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var store = built(vault, appRole(vault))) {

      // when: the check runs while the session is logging
      final var check = executor.submit(store::check);
      assertThat(warnReached.await(10, TimeUnit.SECONDS)).isTrue();

      // then: it has not returned, however long it is given, and returns once the WARN is out
      Awaitility.await()
          .during(Duration.ofMillis(300))
          .atMost(Duration.ofSeconds(5))
          .until(() -> !check.isDone());
      release.countDown();
      check.get(10, TimeUnit.SECONDS);
    } finally {
      release.countDown();
      sessionLog.setLevel(levelBefore);
      sessionLog.removeAppender(holding);
      holding.stop();
      executor.shutdownNow();
    }
  }

  private static AbstractAppender holdingWarnings(
      final CountDownLatch reached, final CountDownLatch release) {
    return new AbstractAppender(
        "holding", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
      @Override
      public void append(final LogEvent event) {
        if (event.getLevel() == Level.WARN) {
          reached.countDown();
          try {
            release.await(30, TimeUnit.SECONDS);
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        }
      }
    };
  }

  @Test
  void shouldAddTwoSecondsToTheCallTimeoutWithoutOverflowing() {
    // given: a call timeout validation allows, however long
    final var longest = Duration.ofSeconds(Long.MAX_VALUE);

    // when, then
    assertThat(StartupCheck.withTwoSeconds(ONE_SECOND)).isEqualTo(Duration.ofSeconds(3));
    assertThat(StartupCheck.withTwoSeconds(longest)).isEqualTo(longest);
  }

  @Test
  void shouldWaitForTheFirstSignInWithoutOverflowingOnALongTimeout() throws Exception {
    // given: a session that was never started, and a wait that does not fit in nanoseconds
    try (final var vault = StubVault.http();
        final var store = built(vault, appRole(vault), Map.of("SECRET", "s"), false)) {
      final var longest = Duration.ofSeconds(Long.MAX_VALUE);

      // when: close ends the wait, which would be forever
      store.session().close();

      // then: not an ArithmeticException
      assertThat(store.session().awaitFirstSignIn(longest)).isFalse();
    }
  }

  @Test
  void shouldWarnOnceWhenTheStoreIsStillSigningInAfterTheWait() throws Exception {
    // given: a session that was never started, so its first sign-in does not end
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {
      final var config = appRole(vault);
      config.callTimeout = ONE_SECOND;
      try (final var store = built(vault, config, Map.of("SECRET", "s"), false)) {
        final var started = System.nanoTime();

        // when
        store.check();

        // then: after the call timeout and two seconds, and without asking Vault anything
        assertThat(Duration.ofNanos(System.nanoTime() - started))
            .isBetween(Duration.ofMillis(2900), Duration.ofSeconds(8));
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains(
                "is still signing in", "call timeout of 1000 ms", "The cluster starts anyway");
        assertThat(vault.requests()).isEmpty();
      }
    }
  }

  @Test
  void shouldKeepTheInterruptAndSaySoWhenTheCallerIsInterrupted() throws Exception {
    // given: a session that never signs in, and a caller that is interrupted
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG)) {
      try (final var store = built(vault, appRole(vault), Map.of("SECRET", "s"), false)) {
        Thread.currentThread().interrupt();
        try {

          // when
          store.check();

          // then: the interrupt is still set for whoever builds the store, and one INFO says why
          assertThat(Thread.currentThread().isInterrupted()).isTrue();
          assertThat(log.messagesAt(Level.INFO)).singleElement().asString().contains("interrupted");
          assertThat(log.messagesAt(Level.WARN)).isEmpty();
        } finally {
          Thread.interrupted();
        }
      }
    }
  }

  @Test
  void shouldNeverLogACredentialNorAToken() throws Exception {
    // given: a Vault that signs in, and refuses the token with an answer that quotes secrets
    try (final var vault =
            StubVault.http()
                .answering(LOGIN, 200, authBody("canary-token"))
                .answeringLookupFor("canary-token", 403);
        final var log = LogCapturer.capturing(StartupCheck.class, Level.DEBUG);
        final var sessionLog = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = appRole(vault);

      // when
      try (final var store = built(vault, config, Map.of("SECRET", "canary-secret-id"), true)) {
        store.check();

        // then
        assertThat(log.messagesAt(Level.WARN)).hasSize(1);
        for (final var canary : List.of("canary-token", "canary-secret-id")) {
          assertThat(log.containsInMessagesOrThrowables(canary)).as(canary).isFalse();
          assertThat(sessionLog.containsInMessagesOrThrowables(canary)).as(canary).isFalse();
        }
      }
    }
  }

  private static String authBody(final String token) {
    return "{\"auth\":{\"client_token\":\""
        + token
        + "\",\"lease_duration\":3600,\"renewable\":true}}";
  }

  private static TestConfig appRole(final StubVault vault) {
    return TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
  }

  private static List<String> paths(final StubVault vault) {
    return vault.requests().stream().map(StubVault.Request::rawPath).toList();
  }

  private static Built built(final StubVault vault, final TestConfig config) {
    return built(vault, config, Map.of("SECRET", "s"), true);
  }

  private static Built built(
      final StubVault vault, final TestConfig config, final Map<String, String> environment) {
    return built(vault, config, environment, true);
  }

  private static Built built(
      final StubVault vault,
      final TestConfig config,
      final Map<String, String> environment,
      final boolean start) {
    final var built = config.build();
    final var registry = new SimpleMeterRegistry();
    final var clients = new HashiCorpVaultClients(built, IDENTITY);
    final var session =
        new HashiCorpVaultSession(
            built,
            clients,
            environment::get,
            Duration.ofMillis(10),
            Duration.ofMillis(40),
            HashiCorpVaultSession.REFUSED_RETRY_DELAY,
            () -> 0.5,
            IDENTITY,
            new HashiCorpVaultMetrics(registry, IDENTITY.storeId()));
    if (start) {
      session.start();
    }
    return new Built(built, session, clients, registry);
  }

  /** A session and its clients, closed together. */
  private record Built(
      HashiCorpVaultStoreConfig config,
      HashiCorpVaultSession session,
      HashiCorpVaultClients clients,
      SimpleMeterRegistry registry)
      implements AutoCloseable {

    void check() {
      StartupCheck.probe(session, clients, config, IDENTITY);
    }

    @Override
    public void close() {
      session.close();
      clients.close();
    }
  }
}
