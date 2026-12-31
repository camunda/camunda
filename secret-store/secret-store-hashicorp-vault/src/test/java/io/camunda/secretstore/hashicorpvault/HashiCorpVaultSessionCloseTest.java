/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.junit.jupiter.api.io.TempDir;

/** What a session does with its token when it is closed. */
final class HashiCorpVaultSessionCloseTest {

  private static final String LOGIN = "/v1/auth/approle/login";
  private static final String REVOKE = "/v1/auth/token/revoke-self";
  private static final String TOKEN_HEADER = "X-vault-token";
  private static final String ISSUED_TOKEN = "signed-in-token";
  private static final Duration PATIENCE = Duration.ofSeconds(10);
  private static final Duration CALL_TIMEOUT = Duration.ofMillis(200);
  // the driver's own read timeout is the call timeout in whole seconds, rounded up
  private static final Duration DRIVER_READ_TIMEOUT = Duration.ofSeconds(1);

  @TempDir private Path tempDir;

  @Test
  void shouldRevokeTheTokenOfAnAppRoleSignInOnClose() throws Exception {
    assertRevokesOnClose(address -> TestConfig.at(address).appRole("r", null, "SECRET"));
  }

  @Test
  void shouldRevokeTheTokenOfAKubernetesSignInOnClose() throws Exception {
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "service-account-jwt");
    assertRevokesOnClose(
        address -> {
          final var config = TestConfig.at(address).kubernetes("r");
          config.jwtPath = jwt.toString();
          return config;
        });
  }

  private void assertRevokesOnClose(final Function<String, TestConfig> configAt) throws Exception {
    // given: signed in, with the renewal waiting
    try (final var vault = StubVault.http().answering(REVOKE, 204, "")) {
      final var config = configAt.apply(vault.address("http"));
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);
        // the client is visible a moment before the renewal is queued
        await()
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(running.session().scheduledTasks()).isOne());

        // when
        running.session().close();

        // then: one revocation, with the token the store was given, and nothing left scheduled
        final var revocations = revocations(vault);
        assertThat(revocations).as("revocations of the token").hasSize(1);
        assertThat(revocations.get(0).method()).isEqualTo("POST");
        assertThat(revocations.get(0).header(TOKEN_HEADER)).containsExactly(ISSUED_TOKEN);
        assertThat(running.session().scheduledTasks()).isZero();
      }
    }
  }

  @Test
  void shouldNotRevokeTheTokenOfTheTokenMethod() throws Exception {
    // given: the token is the operator's, not the store's
    try (final var vault = StubVault.http().answering(REVOKE, 204, "")) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = null;
      config.tokenEnv = "TOKEN";
      try (final var running = started(config, Map.of("TOKEN", "operator-token"))) {
        awaitSignedIn(running);

        // when
        running.session().close();

        // then
        assertThat(revocations(vault)).as("revocations of the operator's token").isEmpty();
      }
    }
  }

  @Test
  void shouldNotAskVaultWhenItNeverSignedIn() throws Exception {
    // given: Vault refuses the sign-in, so the store holds no token
    try (final var vault = StubVault.http().answering(LOGIN, 403, "{}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        assertThat(vault.awaitRequest(PATIENCE)).isTrue();

        // when
        running.session().close();

        // then
        assertThat(revocations(vault)).as("revocations without a token").isEmpty();
        assertThatThrownBy(running.session()::client)
            .isInstanceOf(SecretStoreUnavailableException.class);
      }
    }
  }

  @TestFactory
  Stream<DynamicTest> shouldCloseAndOnlyLogWhenVaultRefusesTheRevocation() {
    return IntStream.of(400, 403, 500, 503)
        .mapToObj(
            status ->
                DynamicTest.dynamicTest(
                    "an answer of " + status, () -> assertCloseSurvivesRefusal(status)));
  }

  private static void assertCloseSurvivesRefusal(final int status) throws Exception {
    // given
    try (final var vault = StubVault.http().answering(REVOKE, status, "{\"errors\":[\"nope\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);

        // when / then
        assertThatCode(running.session()::close)
            .as("close after an answer of " + status)
            .doesNotThrowAnyException();
        assertThat(log.messagesAt(Level.DEBUG))
            .as("log after an answer of " + status)
            .filteredOn(message -> message.contains("could not revoke its token"))
            .singleElement()
            .asString()
            .contains("HTTP " + status)
            .doesNotContain(ISSUED_TOKEN, "nope");
      }
    }
  }

  @Test
  void shouldCloseWhenVaultCannotBeReached() throws Exception {
    // given: signed in, and then Vault goes away
    try (final var vault = StubVault.http().answering(REVOKE, 204, "");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);
        vault.close();

        // when / then
        assertThatCode(running.session()::close).doesNotThrowAnyException();
        assertThat(log.messagesAt(Level.DEBUG))
            .anyMatch(message -> message.contains("could not revoke its token"));
      }
    }
  }

  @Test
  void shouldCloseWithinTheCallTimeoutWhenVaultDoesNotAnswerTheRevocation() throws Exception {
    // given
    try (final var vault =
        StubVault.http()
            .answering(REVOKE, 204, "")
            .delayingAnswers(REVOKE, Duration.ofMinutes(1))) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      config.callTimeout = CALL_TIMEOUT;
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);

        // when
        final var begin = System.nanoTime();
        running.session().close();
        final var took = Duration.ofNanos(System.nanoTime() - begin);

        // then: the call timeout ends the wait, not the driver's longer read timeout, which a call
        // outside bounded would have waited for: the test fails if the revocation skips bounded
        assertThat(revocations(vault)).as("the revocation was asked for").hasSize(1);
        assertThat(took)
            .as("how long close took")
            .isLessThan(DRIVER_READ_TIMEOUT.minus(CALL_TIMEOUT));
      }
    }
  }

  @Test
  void shouldCloseWithoutRevokingWhenTheCallerIsInterrupted() throws Exception {
    // given: signed in, and a thread whose interrupt is pending, which the call refuses to run on
    try (final var vault = StubVault.http().answering(REVOKE, 204, "")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);
        Thread.currentThread().interrupt();
        try {
          // when / then
          assertThatCode(running.session()::close).doesNotThrowAnyException();
          assertThat(Thread.currentThread().isInterrupted()).as("interrupt kept").isTrue();
        } finally {
          // clears the flag for the next test
          Thread.interrupted();
        }
        assertThat(revocations(vault)).as("revocations from an interrupted thread").isEmpty();
      }
    }
  }

  @Test
  void shouldRevokeOnlyOnceWhenClosedTwice() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(REVOKE, 204, "")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(running);

        // when
        running.session().close();
        running.session().close();

        // then
        assertThat(revocations(vault)).as("revocations after two closes").hasSize(1);
      }
    }
  }

  @Test
  void shouldCloseWhileASignInIsOnItsWay() throws Exception {
    // given: Vault is slow to answer the sign-in, so the store holds no token yet
    try (final var vault =
        StubVault.http().answering(REVOKE, 204, "").delayingAnswers(LOGIN, Duration.ofMinutes(1))) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"))) {
        assertThat(vault.awaitRequest(PATIENCE)).as("the sign-in was sent").isTrue();

        // when
        final var begin = System.nanoTime();
        assertThatCode(running.session()::close).doesNotThrowAnyException();
        final var took = Duration.ofNanos(System.nanoTime() - begin);

        // then: it did not wait for the sign-in, and has no token to revoke
        assertThat(took).as("how long close took").isLessThan(Duration.ofSeconds(5));
        assertThat(revocations(vault)).as("revocations of a token it never saw").isEmpty();
        assertThatThrownBy(running.session()::client)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("closed");
      }
    }
  }

  private static List<StubVault.Request> revocations(final StubVault vault) {
    return vault.requests().stream().filter(r -> r.rawPath().startsWith(REVOKE)).toList();
  }

  private static void awaitSignedIn(final Running running) {
    await()
        .atMost(PATIENCE)
        .ignoreException(SecretStoreUnavailableException.class)
        .untilAsserted(running.session()::client);
  }

  private static Running started(final TestConfig config, final Map<String, String> environment) {
    final var built = config.build();
    final var clients = new HashiCorpVaultClients(built);
    final var session =
        new HashiCorpVaultSession(
            built, clients, (Function<String, @Nullable String>) environment::get);
    session.start();
    return new Running(session, clients);
  }

  /** A started session, closed together with the clients it signs in through. */
  private record Running(HashiCorpVaultSession session, HashiCorpVaultClients clients)
      implements AutoCloseable {

    @Override
    public void close() {
      session.close();
      clients.close();
    }
  }
}
