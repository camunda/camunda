/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.github.jopenlibs.vault.Vault;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultSessionTest {

  private static final String TOKEN_HEADER = "X-vault-token";
  private static final Duration MIN_DELAY = Duration.ofMillis(10);
  private static final Duration MAX_DELAY = Duration.ofMillis(40);
  private static final Duration PATIENCE = Duration.ofSeconds(10);

  @TempDir private Path tempDir;

  @Test
  void shouldSignInWithAppRoleWithTheSecretIdFromAFile() throws Exception {
    // given
    final var secretId = Files.writeString(tempDir.resolve("secret-id"), "file-secret-id\n");
    try (final var vault = StubVault.http()) {
      final var config =
          TestConfig.at(vault.address("http")).appRole("the-role", secretId.toString(), null);

      // when
      try (final var session = started(config, Map.of())) {

        // then
        awaitSignedIn(session);
        final var login = vault.requests().get(0);
        assertThat(login.rawPath()).isEqualTo("/v1/auth/approle/login");
        assertThat(login.body())
            .contains("\"role_id\":\"the-role\"", "\"secret_id\":\"file-secret-id\"");
      }
    }
  }

  @Test
  void shouldSignInWithAppRoleWithTheSecretIdFromTheEnvironment() throws Exception {
    // given
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("the-role", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", " env-secret-id "))) {

        // then
        awaitSignedIn(session);
        assertThat(vault.requests().get(0).body()).contains("\"secret_id\":\"env-secret-id\"");
      }
    }
  }

  @Test
  void shouldSignInWithKubernetesWithTheServiceAccountTokenFromTheJwtPath() throws Exception {
    // given
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("the-role");
      config.jwtPath = jwt.toString();
      config.authMount = "k8s";

      // when
      try (final var session = started(config, Map.of())) {

        // then
        awaitSignedIn(session);
        final var login = vault.requests().get(0);
        assertThat(login.rawPath()).isEqualTo("/v1/auth/k8s/login");
        assertThat(login.body()).contains("\"role\":\"the-role\"", "\"jwt\":\"the-jwt\"");
        session.client().logical().read("secret/api-key");
        assertThat(vault.requests().get(1).header(TOKEN_HEADER)).containsExactly("signed-in-token");
      }
    }
  }

  @Test
  void shouldUseATokenAsItIsFromAFileOrTheEnvironmentWithoutCallingVault() throws Exception {
    // given
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "file-token\n");
    try (final var vault = StubVault.http()) {
      final var fromFile = TestConfig.at(vault.address("http"));
      fromFile.tokenFile = tokenFile.toString();
      final var fromEnvironment = TestConfig.at(vault.address("http"));
      fromEnvironment.tokenFile = null;
      fromEnvironment.tokenEnv = "TOKEN";

      // when
      try (final var first = started(fromFile, Map.of());
          final var second = started(fromEnvironment, Map.of("TOKEN", "env-token"))) {
        awaitSignedIn(first);
        awaitSignedIn(second);
        first.client().logical().read("secret/a");
        second.client().logical().read("secret/a");

        // then: no sign-in call, each store reads with its own token
        assertThat(vault.requests())
            .extracting(request -> request.header(TOKEN_HEADER))
            .containsExactlyInAnyOrder(List.of("file-token"), List.of("env-token"));
      }
    }
  }

  @Test
  void shouldReportUnavailableNotFailObscurelyWhileSigningInKeepsFailingAndKeepRetrying()
      throws Exception {
    // given
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {

        // then: it keeps trying, and meanwhile the store is unavailable
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= 3);
        assertThatThrownBy(session::client)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("not signed in yet");

        // and recovers once Vault answers
        vault.answering(200, StubVault.OK_BODY);
        awaitSignedIn(session);
      }
    }
  }

  @Test
  void shouldStayUnavailableWithoutCallingVaultWhenACredentialIsMissingOrBlank() throws Exception {
    // given: every credential source, once missing and once blank
    final var missing = tempDir.resolve("missing").toString();
    final var blank = Files.writeString(tempDir.resolve("blank"), " \n").toString();
    try (final var vault = StubVault.http()) {
      final var address = vault.address("http");
      final var appRoleFile = TestConfig.at(address).appRole("r", missing, null);
      final var appRoleBlankFile = TestConfig.at(address).appRole("r", blank, null);
      final var appRoleEnv = TestConfig.at(address).appRole("r", null, "SECRET_ID");
      final var jwtMissing = TestConfig.at(address).kubernetes("r");
      jwtMissing.jwtPath = missing;
      final var jwtBlank = TestConfig.at(address).kubernetes("r");
      jwtBlank.jwtPath = blank;
      final var tokenMissing = TestConfig.at(address);
      tokenMissing.tokenFile = missing;
      final var tokenBlank = TestConfig.at(address);
      tokenBlank.tokenFile = blank;
      final var tokenEnv = TestConfig.at(address);
      tokenEnv.tokenFile = null;
      tokenEnv.tokenEnv = "TOKEN";
      final var all =
          List.of(
              appRoleFile,
              appRoleBlankFile,
              appRoleEnv,
              jwtMissing,
              jwtBlank,
              tokenMissing,
              tokenBlank,
              tokenEnv);

      for (final var config : all) {
        // an unset variable and a blank one are the same to the session
        for (final var environment :
            List.<Function<String, @Nullable String>>of(name -> null, name -> "  ")) {
          try (final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN);
              final var session = started(config, environment, MIN_DELAY, MAX_DELAY)) {

            // when
            await().atMost(PATIENCE).until(() -> !log.messagesAt(Level.WARN).isEmpty());

            // then
            assertThatThrownBy(session::client)
                .isInstanceOf(SecretStoreUnavailableException.class)
                .hasMessageContaining("not signed in yet");
          }
        }
      }
      assertThat(vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldWarnOnceWhenVaultStartsRefusingTheSignInAfterAnOutage() throws Exception {
    // given: Vault is sealed first
    try (final var vault = StubVault.http().answering(503, "{}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 1);

        // when: it is unsealed, but refuses the credential
        vault.answering(403, "{\"errors\":[\"permission denied\"]}");

        // then: the refusal is warned about, once
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 2);
        final var seen = vault.requests().size();
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= seen + 3);
        assertThat(log.messagesAt(Level.WARN)).hasSize(2);
        assertThat(log.messagesAt(Level.WARN).get(1)).contains("HTTP 403");
      }
    }
  }

  @Test
  void shouldSignInOnceTheCredentialFileAppears() throws Exception {
    // given: a service account token not projected yet
    final var jwt = tempDir.resolve("jwt");
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN)) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();
      try (final var session = started(config, Map.of())) {
        // the first attempt has failed, so the file is read again by a retry, not by the first try
        await().atMost(PATIENCE).until(() -> !log.messagesAt(Level.WARN).isEmpty());
        assertThatThrownBy(session::client).isInstanceOf(SecretStoreUnavailableException.class);
        assertThat(vault.requests()).isEmpty();

        // when
        Files.writeString(jwt, "the-jwt");

        // then
        awaitSignedIn(session);
      }
    }
  }

  @Test
  void shouldRetryASignInVaultRefusesOnlyAtTheLongestWait() throws Exception {
    // given: a wrong secret_id, which Vault counts towards locking the role out
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when: the shortest wait would be 10 ms, the longest 2.5 s, at least 2 s with jitter,
      // well past the 1 s watched below even when the first poll is late
      try (final var session =
          started(config, Map.of("SECRET", "wrong"), MIN_DELAY, Duration.ofMillis(2500))) {
        await().atMost(PATIENCE).until(() -> !vault.requests().isEmpty());

        // then: and the store says so, rather than that it has not signed in yet
        await()
            .atMost(PATIENCE)
            .untilAsserted(
                () -> assertThatThrownBy(session::client).hasMessageContaining("refused"));
        await()
            .during(Duration.ofMillis(1000))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(vault.requests()).hasSize(1));
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= 2);
      }
    }
  }

  @Test
  void shouldSpreadTheWaitByUpToTwentyPercentEitherWay() {
    // given
    final var delay = Duration.ofSeconds(10);

    // when / then
    assertThat(HashiCorpVaultSession.withJitter(delay, 0)).isEqualTo(Duration.ofSeconds(8));
    assertThat(HashiCorpVaultSession.withJitter(delay, 0.5)).isEqualTo(delay);
    assertThat(HashiCorpVaultSession.withJitter(delay, 0.999999))
        .isBetween(Duration.ofMillis(11990), Duration.ofSeconds(12));
  }

  @Test
  void shouldKeepRetryingAfterAnErrorNotAnException() throws Exception {
    // given: the first attempt dies with an Error, as a driver class that cannot load would
    final var calls = new AtomicInteger();
    final Function<String, @Nullable String> environment =
        name -> {
          if (calls.getAndIncrement() == 0) {
            throw new NoClassDefFoundError("driver class");
          }
          return "secret-id";
        };
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, environment, MIN_DELAY, MAX_DELAY)) {

        // then
        awaitSignedIn(session);
        assertThat(calls).hasValueGreaterThan(1);
      }
    }
  }

  @Test
  void shouldNotKeepAClientWhenSigningInEndsAfterClose() throws Exception {
    // given: a sign-in that is past its check for being closed when close() arrives
    final var reading = new CountDownLatch(1);
    final var closed = new CountDownLatch(1);
    final Function<String, @Nullable String> environment =
        name -> {
          reading.countDown();
          try {
            closed.await();
          } catch (final InterruptedException e) {
            // close() interrupts the thread; carry on, as a call that does not notice would
          }
          return "secret-id";
        };
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.INFO)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      final var built = config.build();
      final var clients = new HashiCorpVaultClients(built);
      final var session = new HashiCorpVaultSession(built, clients, environment);
      session.start();
      assertThat(reading.await(10, TimeUnit.SECONDS)).isTrue();

      // when
      session.close();
      closed.countDown();

      // then: it did sign in, and then dropped the client without announcing it
      await().atMost(PATIENCE).until(() -> !vault.requests().isEmpty());
      await()
          .during(Duration.ofMillis(300))
          .atMost(PATIENCE)
          .untilAsserted(
              () -> {
                assertThatThrownBy(session::client).hasMessageContaining("closed");
                assertThat(log.messagesAt(Level.INFO)).isEmpty();
              });
      clients.close();
    }
  }

  @Test
  void shouldNotClaimToHaveSignedInWhenItOnlyReadATokenAndKeepRetryingUntilItIsThere()
      throws Exception {
    // given
    final var tokenFile = tempDir.resolve("token");
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.INFO)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var session = started(config, Map.of())) {
        await().atMost(PATIENCE).until(() -> !log.messagesAt(Level.WARN).isEmpty());

        // when
        Files.writeString(tokenFile, "the-token");
        awaitSignedIn(session);

        // then: the session logs after it publishes the client, so wait for the line too
        await()
            .atMost(PATIENCE)
            .untilAsserted(
                () ->
                    assertThat(log.messagesAt(Level.INFO))
                        .singleElement()
                        .asString()
                        .contains("is using the token it read", "after failing to")
                        .doesNotContain("signed in"));
        assertThat(vault.requests()).isEmpty();
      }
    }
  }

  @Test
  void shouldWaitTheLongestAfterARefusalAndStartAgainWhenAnotherFailureFollows() {
    // given
    final var min = Duration.ofSeconds(1);
    final var max = Duration.ofSeconds(30);
    final var four = Duration.ofSeconds(4);

    // then: a refusal waits the longest, however it was reached
    assertThat(HashiCorpVaultSession.delayAfterFailure(min, false, true, min, max)).isEqualTo(max);
    assertThat(HashiCorpVaultSession.delayAfterFailure(max, true, true, min, max)).isEqualTo(max);
    // and Vault going down after a refusal is an outage again, which starts over
    assertThat(HashiCorpVaultSession.delayAfterFailure(max, true, false, min, max)).isEqualTo(min);
    // while an outage that goes on keeps its own pace
    assertThat(HashiCorpVaultSession.delayAfterFailure(four, false, false, min, max))
        .isEqualTo(four);
  }

  @Test
  void shouldDoubleTheWaitUpToTheMaximum() {
    // when
    final var delays = new ArrayList<Duration>();
    var delay = HashiCorpVaultSession.MIN_RETRY_DELAY;
    for (int i = 0; i < 8; i++) {
      delays.add(delay);
      delay = HashiCorpVaultSession.nextRetryDelay(delay, HashiCorpVaultSession.MAX_RETRY_DELAY);
    }

    // then
    assertThat(delays)
        .extracting(Duration::toSeconds)
        .containsExactly(1L, 2L, 4L, 8L, 16L, 30L, 30L, 30L);
  }

  @Test
  void shouldStopSigningInOnceClosed() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(503, "{}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      final var session = started(config, Map.of("SECRET", "s"));
      await().atMost(PATIENCE).until(() -> !vault.requests().isEmpty());

      // when
      session.close();
      final var seen = vault.requests().size();

      // then: nothing more arrives, bar a call that was already on its way
      await()
          .during(Duration.ofMillis(300))
          .atMost(PATIENCE)
          .untilAsserted(() -> assertThat(vault.requests().size()).isLessThanOrEqualTo(seen + 1));
      assertThatThrownBy(session::client)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("closed");
    }
  }

  @Test
  void shouldNeverLogACredentialNorAToken() throws Exception {
    // given: every method, with Vault echoing the credential back in its errors, and then
    // succeeding with a token
    final var echo = "{\"errors\":[\"rejected s3cr3t-id r0le-id s3cr3t-jwt t0ken-value\"]}";
    final var success =
        "{\"auth\":{\"client_token\":\"issued-t0ken\",\"lease_duration\":60,\"renewable\":true}}";
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "s3cr3t-jwt");
    final var secretId = Files.writeString(tempDir.resolve("secret-id"), "s3cr3t-id");
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "t0ken-value");
    try (final var vault = StubVault.http().answering(403, echo);
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var kubernetes = TestConfig.at(vault.address("http")).kubernetes("r0le-id");
      kubernetes.jwtPath = jwt.toString();
      final var approle =
          TestConfig.at(vault.address("http")).appRole("r0le-id", secretId.toString(), null);
      final var token = TestConfig.at(vault.address("http"));
      token.tokenFile = tokenFile.toString();

      // when
      try (final var first = started(kubernetes, Map.of());
          final var second = started(approle, Map.of());
          final var third = started(token, Map.of())) {
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= 6);
        vault.answering(200, success);
        awaitSignedIn(first);
        awaitSignedIn(second);
        awaitSignedIn(third);
      }

      // then
      assertThat(log.messages()).isNotEmpty();
      for (final var secret :
          List.of("s3cr3t-id", "s3cr3t-jwt", "t0ken-value", "issued-t0ken", "r0le-id")) {
        assertThat(log.containsInMessagesOrThrowables(secret)).as(secret).isFalse();
      }
      assertThat(log.messagesAt(Level.WARN)).hasSize(2);
    }
  }

  @Test
  void shouldSignInEachStoreWithItsOwnToken() throws Exception {
    // given: two stores, as two physical tenants, signing in on the same Vault
    try (final var vault = StubVault.http();
        final var one = started(tokenFromEnvironment(vault), Map.of("TOKEN", "token-one"));
        final var two = started(tokenFromEnvironment(vault), Map.of("TOKEN", "token-two"))) {
      awaitSignedIn(one);
      awaitSignedIn(two);

      // when
      one.client().logical().read("secret/a");
      two.client().logical().read("secret/a");

      // then
      assertThat(vault.requests())
          .extracting(request -> request.header(TOKEN_HEADER))
          .doesNotHaveDuplicates();
    }
  }

  private static TestConfig tokenFromEnvironment(final StubVault vault) {
    final var config = TestConfig.at(vault.address("http"));
    config.tokenFile = null;
    config.tokenEnv = "TOKEN";
    return config;
  }

  /** Waits until signed in: the client is unavailable until then, which is not an assertion. */
  private static void awaitSignedIn(final Running session) {
    await()
        .atMost(PATIENCE)
        .ignoreException(SecretStoreUnavailableException.class)
        .untilAsserted(session::client);
  }

  private static Running started(final TestConfig config, final Map<String, String> environment) {
    return started(config, environment, MIN_DELAY, MAX_DELAY);
  }

  private static Running started(
      final TestConfig config,
      final Map<String, String> environment,
      final Duration minDelay,
      final Duration maxDelay) {
    return started(
        config, (Function<String, @Nullable String>) environment::get, minDelay, maxDelay);
  }

  private static Running started(
      final TestConfig config,
      final Function<String, @Nullable String> environment,
      final Duration minDelay,
      final Duration maxDelay) {
    final var built = config.build();
    final var clients = new HashiCorpVaultClients(built);
    final var session = new HashiCorpVaultSession(built, clients, environment, minDelay, maxDelay);
    session.start();
    return new Running(session, clients);
  }

  /** A started session, closed together with the clients it signs in through. */
  private record Running(HashiCorpVaultSession session, HashiCorpVaultClients clients)
      implements AutoCloseable {

    Vault client() {
      return session.client();
    }

    @Override
    public void close() {
      session.close();
      clients.close();
    }
  }
}
