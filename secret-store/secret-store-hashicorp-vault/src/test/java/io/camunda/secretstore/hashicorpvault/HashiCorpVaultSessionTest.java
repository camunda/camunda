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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultSessionTest {

  private static final String TOKEN_HEADER = "X-vault-token";
  private static final String LOGIN = "/v1/auth/approle/login";
  private static final String RENEW = "/v1/auth/token/renew-self";
  private static final Duration MIN_DELAY = Duration.ofMillis(10);
  private static final Duration MAX_DELAY = Duration.ofMillis(40);
  private static final Duration HOUR = Duration.ofHours(1);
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
    final var secretId = Files.writeString(tempDir.resolve("secret-id"), "s");
    try (final var vault = StubVault.http().answering(503, "{}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config =
          TestConfig.at(vault.address("http")).appRole("r", secretId.toString(), null);
      try (final var session = started(config, Map.of(), MIN_DELAY, MAX_DELAY)) {
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 1);

        // when: it is unsealed, but refuses the credential
        vault.answering(403, "{\"errors\":[\"permission denied\"]}");

        // then: the refusal is warned about, once
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 2);
        // and the refused credential is held back, not asked again, over the next checks
        final var seen = vault.requests().size();
        final var held = heldBackChecks(log);
        await().atMost(PATIENCE).until(() -> heldBackChecks(log) >= held + 8);
        assertThat(vault.requests()).hasSize(seen);
        assertThat(log.messagesAt(Level.WARN)).hasSize(2);
        assertThat(log.messagesAt(Level.WARN).get(1))
            .contains(
                "HTTP 403", "not sent again until it changes, or after 15 minutes at the earliest");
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
  void shouldNotSendARefusedCredentialAgainUntilItChanges() throws Exception {
    // given: a wrong secret_id in a file, which Vault counts towards locking the role out
    final var secretId = Files.writeString(tempDir.resolve("secret-id"), "wrong");
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config =
          TestConfig.at(vault.address("http")).appRole("r", secretId.toString(), null);

      // when: the file is checked every few milliseconds, the cool-down is an hour
      try (final var session = started(config, Map.of(), MIN_DELAY, Duration.ofMillis(50), HOUR)) {
        await().atMost(PATIENCE).until(() -> !vault.requests().isEmpty());

        // then: the store says it was refused, and the same secret_id is not sent again
        await()
            .atMost(PATIENCE)
            .untilAsserted(
                () -> assertThatThrownBy(session::client).hasMessageContaining("refused"));
        final var held = heldBackChecks(log);
        await().atMost(PATIENCE).until(() -> heldBackChecks(log) >= held + 8);
        assertThat(vault.requests()).hasSize(1);
        // and the operator is told why, at WARN once and at DEBUG for each check after
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains("not sent again until it changes, or after 60 minutes at the earliest")
            .doesNotContain("wrong");

        // when: the secret_id is fixed, without a restart
        vault.answering(200, StubVault.OK_BODY);
        Files.writeString(secretId, "right");

        // then: the new secret_id is the next one sent, once it has been seen twice
        awaitSignedIn(session);
        assertThat(vault.requests()).hasSize(2);
        assertThat(vault.requests().get(1).body()).contains("right").doesNotContain("wrong");
      }
    }
  }

  @Test
  void shouldSendAChangedRefusedSecretIdOnlyOnceTwoChecksInARowHaveSeenIt() throws Exception {
    // given: Vault refuses everything, and the secret_id read is "wrong", then "other" for good
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      final var reads = new ScriptedReads(vault, "wrong", "other");

      // when
      try (final var session = started(config, reads, MIN_DELAY, MAX_DELAY)) {
        await().atMost(PATIENCE).until(() -> reads.count() >= 8);

        // then: the first read of "other" held it back, the second one sent it
        assertThat(reads.requestsAtRead(1)).isEqualTo(1);
        assertThat(reads.requestsAtRead(2)).isEqualTo(1);
        assertThat(vault.requests()).hasSize(2);
        assertThat(vault.requests().get(1).body()).contains("other").doesNotContain("wrong");
        assertThat(changedChecks(log)).isEqualTo(1);
        // and holding a value back is not a refusal: the WARNs are Vault's refusals of "wrong" and
        // then of "other"
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 2);
        assertThat(log.messagesAt(Level.WARN).get(1)).contains("HTTP 403").doesNotContain("other");
      }
    }
  }

  @Test
  void shouldNeedTwoNewChecksForAChangedSecretIdWhenItWasUnreadableBetween() throws Exception {
    // given: "wrong" is refused, then the secret_id is read as "other", not at all, and "other"
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      final var reads = new ScriptedReads(vault, "wrong", "other", null, "other");

      // when
      try (final var session = started(config, reads, MIN_DELAY, MAX_DELAY)) {
        await().atMost(PATIENCE).until(() -> reads.count() >= 9);

        // then: the second "other" is a first sighting again, so only the third read sends it
        assertThat(reads.requestsAtRead(3)).isEqualTo(1);
        assertThat(reads.requestsAtRead(4)).isEqualTo(1);
        assertThat(vault.requests()).hasSize(2);
        assertThat(changedChecks(log)).isEqualTo(2);
        // and Vault refusing the new value is news again, which holding it back was not
        assertThat(log.messagesAt(Level.WARN)).hasSize(2);
        assertThat(log.messagesAt(Level.WARN).get(1)).contains("HTTP 403");
      }
    }
  }

  private static long heldBackChecks(final LogCapturer log) {
    return log.messagesAt(Level.DEBUG).stream()
        .filter(m -> m.contains("refused the secret_id, which has not changed since"))
        .count();
  }

  private static long changedChecks(final LogCapturer log) {
    // holding a changed value back is always logged at DEBUG, never at WARN
    return log.messagesAt(Level.DEBUG).stream()
        .filter(m -> m.contains("which has changed since"))
        .count();
  }

  @Test
  void shouldKeepRetryingAKubernetesTokenVaultRefusesWithoutHoldingItBack() throws Exception {
    // given: Vault's lockout does not cover Kubernetes, and a refusal is often fixed in Vault
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN)) {
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();

      // when: the same token is refused
      try (final var session = started(config, Map.of(), MIN_DELAY, Duration.ofMillis(50), HOUR)) {
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= 3);

        // then: the operator is told it keeps retrying, not that a secret_id is held back
        await().atMost(PATIENCE).until(() -> !log.messagesAt(Level.WARN).isEmpty());
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains("Retrying, backing off")
            .doesNotContain("secret_id");

        // and it is sent again, and signs in once Vault accepts it
        vault.answering(200, StubVault.OK_BODY);
        awaitSignedIn(session);
      }
    }
  }

  @Test
  void shouldNotSendAnUnchangedRefusedCredentialAgainWithinTheCoolDown() throws Exception {
    // given: Vault refuses the secret_id; the cool-down is far longer than the test
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      final var reads = new ScriptedReads(vault, "unchanged");
      try (final var session = started(config, reads, MIN_DELAY, Duration.ofMillis(50), HOUR)) {
        await().atMost(PATIENCE).until(() -> !vault.requests().isEmpty());

        // when: the variable is checked several more times
        final var checked = reads.count();
        await().atMost(PATIENCE).until(() -> reads.count() >= checked + 8);

        // then: the secret_id was not sent again
        assertThat(vault.requests()).hasSize(1);
        // and the operator is not told to change a variable that cannot change
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains(
                "sent again after 60 minutes at the earliest",
                "restart with a new secret_id, or use secret-id-file to rotate it")
            .doesNotContain("until it changes");
      }
    }
  }

  @Test
  void shouldSendAnUnchangedRefusedCredentialAgainAfterTheCoolDown() throws Exception {
    // given: Vault refuses the secret_id, perhaps because another node locked the role out
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when: the cool-down is short; waiting is only ever too long for this test, never too short
      final var reads = new ScriptedReads(vault, "unchanged");
      try (final var session =
          started(config, reads, MIN_DELAY, Duration.ofMillis(50), Duration.ofMillis(500))) {
        await().atMost(PATIENCE).until(() -> vault.requests().size() >= 2);

        // then: the same secret_id is sent again and signs in once Vault accepts it
        vault.answering(200, StubVault.OK_BODY);
        awaitSignedIn(session);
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
        // both stores that call Vault have been refused, and say so
        await().atMost(PATIENCE).until(() -> log.messagesAt(Level.WARN).size() == 2);
        // a refused credential is not sent again, so Vault only accepts a new one: it answers
        // before the new credentials are published, or they would be refused and held back too
        vault.answering(200, success);
        Files.writeString(jwt, "n3w-jwt");
        Files.writeString(secretId, "n3w-id");
        awaitSignedIn(first);
        awaitSignedIn(second);
        awaitSignedIn(third);
      }

      // then
      assertThat(log.messages()).isNotEmpty();
      for (final var secret :
          List.of(
              "s3cr3t-id",
              "s3cr3t-jwt",
              "n3w-id",
              "n3w-jwt",
              "t0ken-value",
              "issued-t0ken",
              "r0le-id")) {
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

  @Test
  void shouldKeepRenewingTheSameTokenAndNeverSwapTheClient() throws Exception {
    // given: a token that lives one second, so it is renewed again and again; when the first
    // renewal comes is pinned by renewalDelay, below
    try (final var vault = StubVault.http().answering(LOGIN, 200, auth("t1", 1, true));
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      vault.answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      config.namespace = "team-a";

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);
        final var signedIn = session.client();
        await().atMost(PATIENCE).until(() -> requestsTo(vault, RENEW).size() >= 2);

        // then: one sign-in, and renewals that carry the issued token and the namespace
        assertThat(requestsTo(vault, LOGIN)).hasSize(1);
        assertThat(requestsTo(vault, RENEW))
            .allSatisfy(
                request -> {
                  assertThat(request.header(TOKEN_HEADER)).containsExactly("t1");
                  assertThat(request.header("X-vault-namespace")).containsExactly("team-a");
                });
        assertThat(session.client()).isSameAs(signedIn);
        assertThat(log.containsInMessagesOrThrowables("t1")).isFalse();
      }
    }
  }

  @Test
  void shouldSignInAgainWhenRenewalFailsAndSwapInTheNewClient() throws Exception {
    // given: sign in, then Vault refuses the renewal echoing the token, then signs in again; queued
    // so that the order of the answers does not depend on when the renewal comes
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);
        final var first = session.client();

        // when: Vault starts refusing renewals only now, so that "first" cannot be a replacement
        vault
            .answering(LOGIN, 200, auth("t2", 3600, true))
            .answering(RENEW, 403, "{\"errors\":[\"permission denied t1 t2\"]}");
        await().atMost(PATIENCE).until(() -> session.client() != first);

        // then: the new client carries the new token, the failure was logged once, and the
        // recovery is news too
        session.client().logical().read("secret/a");
        assertThat(vault.requests().getLast().header(TOKEN_HEADER)).containsExactly("t2");
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
        assertThat(log.messagesAt(Level.WARN))
            .singleElement()
            .asString()
            .contains("failed to renew its token", "HTTP 403")
            .doesNotContain("t1", "t2");
        assertThat(log.messagesAt(Level.INFO))
            .hasSize(2)
            .last()
            .asString()
            .contains("signed in with", "after failing to");
        assertThat(log.containsInMessagesOrThrowables("t2")).isFalse();
      }
    }
  }

  @Test
  void shouldTreatARenewalAnswerWithoutATtlAsAFailureAndSignInAgain() throws Exception {
    // given: answers the driver reads as a TTL of 0, which at sign-in means "never expires"
    for (final var answer : List.of("{}", "not json", "{\"auth\":{}}", auth("t1", 0, true))) {
      try (final var vault = StubVault.http();
          final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
        vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
        final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
        try (final var session = started(config, Map.of("SECRET", "s"))) {
          awaitSignedIn(session);
          final var first = session.client();

          // when: Vault answers renewals like this only now, so that "first" cannot be a
          // replacement
          vault.answering(LOGIN, 200, auth("t2", 3600, true)).answering(RENEW, 200, answer);
          await().atMost(PATIENCE).until(() -> session.client() != first);

          // then: it signed in again instead of treating the token as one that never expires
          assertThat(requestsTo(vault, LOGIN)).as(answer).hasSize(2);
          assertThat(log.messagesAt(Level.WARN))
              .as(answer)
              .singleElement()
              .asString()
              .contains("failed to renew its token", "holds no TTL");
        }
      }
    }
  }

  @Test
  void shouldKeepTheClientWhileVaultIsSealedAndRecoverOnceItIsUnsealed() throws Exception {
    // given: sign in, then Vault is sealed for the renewal and for every sign-in after it
    final var sealed = "{\"errors\":[\"Vault is sealed\"]}";
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      vault
          .answeringNextWith(200, auth("t1", 1, true))
          .answering(RENEW, 503, sealed)
          .answering(LOGIN, 503, sealed);
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);
        final var first = session.client();

        // when: renewing and signing in again both fail, and are retried
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() >= 4);

        // then: the old client is still there, and the operator got one WARN for the renewal and
        // one for the sign-in after it, the failures after that at DEBUG, and no recovery yet
        assertThat(requestsTo(vault, RENEW)).hasSize(1);
        assertThat(session.client()).isSameAs(first);
        assertThat(log.messagesAt(Level.WARN))
            .hasSize(2)
            .satisfiesExactly(
                renewal -> assertThat(renewal).asString().contains("failed to renew its token"),
                signIn -> assertThat(signIn).asString().contains("failed to sign in with"));
        assertThat(log.messagesAt(Level.INFO)).hasSize(1);

        // when: it is unsealed
        vault.answering(LOGIN, 200, auth("t2", 3600, true));

        // then: recovered, and said so
        await().atMost(PATIENCE).until(() -> session.client() != first);
        assertThat(log.messagesAt(Level.INFO))
            .hasSize(2)
            .last()
            .asString()
            .contains("signed in with", "after failing to");
      }
    }
  }

  @Test
  void shouldSendASecretIdAgainThatVaultRefusedBeforeAnotherOneWorked() throws Exception {
    // given: "a" is refused, so it is held back; "b" works, with a TTL of 3 s, and its renewal
    // fails
    final var secretId = tempDir.resolve("secret-id");
    Files.writeString(secretId, "a");
    try (final var vault = StubVault.http()) {
      vault
          .answeringNextWith(403, "{\"errors\":[\"denied\"]}")
          .answeringNextWith(200, auth("t1", 3, true))
          .answeringNextWith(403, "{\"errors\":[\"denied\"]}")
          .answering(LOGIN, 403, "{\"errors\":[\"denied\"]}");
      final var config =
          TestConfig.at(vault.address("http")).appRole("r", secretId.toString(), null);
      try (final var session = started(config, Map.of(), MIN_DELAY, Duration.ofMillis(50), HOUR)) {
        await().atMost(PATIENCE).until(() -> !requestsTo(vault, LOGIN).isEmpty());
        Files.writeString(secretId, "b");
        awaitSignedIn(session);

        // when: the file is back to "a" by the time the renewal fails and the store signs in again
        Files.writeString(secretId, "a");

        // then: "a" is no longer held back, as "b" worked since: it is sent again
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() >= 3);
        assertThat(requestsTo(vault, LOGIN).get(2).body())
            .contains("\"a\"")
            .doesNotContain("\"b\"");
      }
    }
  }

  @Test
  void shouldWaitTheShortestAgainAfterASignInWorkedWhenARenewalThenFails() throws Exception {
    // given: three failed sign-ins double the wait to 2.4 s, then one works, then its renewal
    // fails and the sign-in that follows fails too
    final var unavailable = "{\"errors\":[\"down\"]}";
    try (final var vault = StubVault.http()) {
      vault
          .answeringNextWith(503, unavailable)
          .answeringNextWith(503, unavailable)
          .answeringNextWith(503, unavailable)
          .answeringNextWith(200, auth("t1", 1, true))
          .answeringNextWith(403, unavailable)
          .answeringNextWith(503, unavailable)
          .answering(LOGIN, 200, auth("t2", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var session =
          started(config, Map.of("SECRET", "s"), Duration.ofMillis(300), Duration.ofSeconds(5))) {
        // when: the fifth sign-in, the one after the failed renewal, has been tried
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() >= 5);

        // then: the sixth try comes after the shortest wait, not the doubled one of before
        await().atMost(Duration.ofMillis(1700)).until(() -> requestsTo(vault, LOGIN).size() >= 6);
      }
    }
  }

  @Test
  void shouldSignInAgainInsteadOfRenewingATokenThatIsNotRenewable() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(LOGIN, 200, auth("t1", 1, false));
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() >= 3);

        // then: nothing is renewed, and each sign-in after the first is not news
        assertThat(requestsTo(vault, RENEW)).isEmpty();
        assertThat(log.messagesAt(Level.INFO))
            .filteredOn(message -> message.contains("signed in with"))
            .hasSize(1);
      }
    }
  }

  @Test
  void shouldSignInAgainWhenTheMaximumLifetimeCutsTheTtlShortAndNotRenewAgain() throws Exception {
    // given: a TTL of 3 s at sign-in, a renewal that answers 1 s because the token's maximum
    // lifetime is nearly over, then a new token; queued per path, as reads must not take them
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      vault
          .answeringNextFor(LOGIN, 200, auth("t1", 3, true))
          .answeringNextFor(RENEW, 200, auth("t1", 1, true))
          .answeringNextFor(LOGIN, 200, auth("t2", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);

        // then: the old token was renewed once and never again, and the new client carries t2
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() == 2);
        awaitServing(vault, session, "t2");
        assertThat(requestsTo(vault, LOGIN)).hasSize(2);
        assertThat(requestsTo(vault, RENEW)).hasSize(1);
        assertThat(log.messagesAt(Level.INFO))
            .anyMatch(m -> m.contains("answered a shorter TTL than the sign-in"))
            .noneMatch(m -> m.contains("not renewable"));
        assertThat(log.messagesAt(Level.WARN)).isEmpty();
      }
    }
  }

  @Test
  void shouldKeepRenewingWhenARenewalAnswersALongerTtlThanTheSignIn() throws Exception {
    // given: a TTL of 2 s at sign-in, and a renewal that answers 3 s, which is no cut-short
    try (final var vault = StubVault.http()) {
      vault
          .answeringNextWith(200, auth("t1", 2, true))
          .answeringNextWith(200, auth("t1", 3, true))
          .answeringNextWith(200, auth("t1", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);

        // then: renewed twice, and not signed in again
        await()
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(requestsTo(vault, RENEW)).hasSize(2));
        assertThat(requestsTo(vault, LOGIN)).hasSize(1);
      }
    }
  }

  @Test
  void shouldSignInAgainWithKubernetesWhenTheMaximumLifetimeCutsTheTtlShort() throws Exception {
    // given
    final var jwt = Files.writeString(tempDir.resolve("jwt"), "the-jwt");
    try (final var vault = StubVault.http()) {
      vault
          .answeringNextFor("/v1/auth/kubernetes/login", 200, auth("t1", 3, true))
          .answeringNextFor(RENEW, 200, auth("t1", 1, true))
          .answeringNextFor("/v1/auth/kubernetes/login", 200, auth("t2", 3600, true));
      final var config = TestConfig.at(vault.address("http")).kubernetes("r");
      config.jwtPath = jwt.toString();

      // when
      try (final var session = started(config, Map.of())) {
        awaitSignedIn(session);

        // then
        await()
            .atMost(PATIENCE)
            .until(() -> requestsTo(vault, "/v1/auth/kubernetes/login").size() == 2);
        awaitServing(vault, session, "t2");
      }
    }
  }

  @Test
  void
      shouldKeepTheOldClientWhenSigningInAfterTheMaximumLifetimeIsRefusedAndNotSendThatSecretIdAgain()
          throws Exception {
    // given: the second sign-in, the one the cut-short TTL asks for, is refused
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      vault
          .answeringNextWith(200, auth("t1", 3, true))
          .answeringNextWith(200, auth("t1", 1, true))
          .answeringNextWith(403, "{\"errors\":[\"denied\"]}");
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);
        final var first = session.client();
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() == 2);

        // then: the refused secret_id is held back, so no third sign-in, and the old client stays
        await()
            .during(Duration.ofMillis(800))
            .atMost(PATIENCE)
            .untilAsserted(
                () -> {
                  assertThat(requestsTo(vault, LOGIN)).hasSize(2);
                  assertThat(session.client()).isSameAs(first);
                });
        assertThat(log.messagesAt(Level.WARN)).singleElement().asString().contains("HTTP 403");
      }
    }
  }

  @Test
  void shouldKeepTheOldClientAndRetryWhenSigningInAfterTheMaximumLifetimeFails() throws Exception {
    // given: the sign-in the cut-short TTL asks for gets a 503 twice, then works
    try (final var vault = StubVault.http()) {
      vault
          .answeringNextFor(LOGIN, 200, auth("t1", 3, true))
          .answeringNextFor(RENEW, 200, auth("t1", 1, true))
          .answeringNextFor(LOGIN, 503, "{}")
          .answeringNextFor(LOGIN, 503, "{}")
          .answeringNextFor(LOGIN, 200, auth("t2", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      // retries 1 s apart, so that the old client can be looked at between them
      try (final var session =
          started(config, Map.of("SECRET", "s"), Duration.ofSeconds(1), Duration.ofSeconds(1))) {
        awaitSignedIn(session);
        final var first = session.client();

        // then: the old client stays until the new sign-in works
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() >= 2);
        // two more retries, 1 s apart, are due before the new client: this one is still the old
        assertThat(session.client()).isSameAs(first);
        await().atMost(PATIENCE).until(() -> requestsTo(vault, LOGIN).size() == 4);
        awaitServing(vault, session, "t2");
      }
    }
  }

  @Test
  void shouldLeaveATokenThatNeverExpiresAlone() throws Exception {
    // given: a lease of 0 means no expiry, whether Vault calls it renewable or not
    try (final var vault = StubVault.http().answering(LOGIN, 200, auth("t1", 0, true))) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        awaitSignedIn(session);

        // then
        await()
            .during(Duration.ofMillis(800))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(vault.requests()).hasSize(1));
      }
    }
  }

  @Test
  void shouldNeverRenewATokenItWasGiven() throws Exception {
    // given
    try (final var vault = StubVault.http()) {
      final var config = tokenFromEnvironment(vault);

      // when
      try (final var session = started(config, Map.of("TOKEN", "given"))) {
        awaitSignedIn(session);

        // then
        await()
            .during(Duration.ofMillis(800))
            .atMost(PATIENCE)
            .untilAsserted(() -> assertThat(vault.requests()).isEmpty());
      }
    }
  }

  @Test
  void shouldStopRenewingAndEndItsThreadOnceClosed() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(LOGIN, 200, auth("t1", 1, true))) {
      vault.answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      final var before = sessionThreads();
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        await().atMost(PATIENCE).until(() -> !requestsTo(vault, RENEW).isEmpty());

        // when: closed here; the try-with-resources closes again, which also covers a failed wait
        session.close();
      }
      final var seen = vault.requests().size();

      // then: nothing more arrives, bar a call that was already on its way, and the thread, which
      // would otherwise stay idle for good, is gone
      await()
          .during(Duration.ofMillis(1500))
          .atMost(PATIENCE)
          .untilAsserted(() -> assertThat(vault.requests().size()).isLessThanOrEqualTo(seen + 1));
      await().atMost(PATIENCE).untilAsserted(() -> assertThat(sessionThreads()).isSubsetOf(before));
    }
  }

  @Test
  void shouldCountTheTimeVaultTookToAnswerAgainstTheTtl() throws Exception {
    // given: a sign-in answered after 2 s with a TTL of 4 s. Vault counts the TTL from its answer,
    // so waiting two thirds of it (2.1 to 3.2 s) only from when the answer arrived would renew at
    // 4.1 to 5.2 s after the request, when the token has ended; 2.1 to 3.2 s is right
    try (final var vault =
        StubVault.http()
            .delayingAnswers(Duration.ofSeconds(2))
            .answering(LOGIN, 200, auth("t1", 4, true))
            .answering(RENEW, 200, auth("t1", 3600, true))) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var session = started(config, Map.of("SECRET", "s"))) {
        await().atMost(PATIENCE).until(() -> !requestsTo(vault, RENEW).isEmpty());

        // then: the renewal reached Vault before the token ended
        final var login = requestsTo(vault, LOGIN).getFirst();
        final var renewal = requestsTo(vault, RENEW).getFirst();
        assertThat(Duration.ofNanos(renewal.receivedAtNanos() - login.receivedAtNanos()))
            .isLessThan(Duration.ofSeconds(4));
      }
    }
  }

  @Test
  void shouldRenewAfterTwoThirdsOfTheLeaseAndNeverSoonerThanTheShortestWait() {
    final var thirty = Duration.ofSeconds(30);
    final var one = Duration.ofSeconds(1);

    assertThat(HashiCorpVaultSession.renewalDelay(thirty, one, 0.5, Duration.ZERO))
        .isEqualTo(Duration.ofSeconds(20));
    assertThat(HashiCorpVaultSession.renewalDelay(thirty, one, 0, Duration.ZERO))
        .isEqualTo(Duration.ofSeconds(16));
    assertThat(HashiCorpVaultSession.renewalDelay(thirty, one, 0.999, Duration.ZERO))
        .isBetween(Duration.ofMillis(23900), Duration.ofSeconds(24));
    assertThat(HashiCorpVaultSession.renewalDelay(Duration.ofSeconds(1), one, 0.5, Duration.ZERO))
        .isEqualTo(one);
    // the time the call took is already gone from the TTL, and what is overdue is not waited for,
    // not even for the shortest wait
    assertThat(HashiCorpVaultSession.renewalDelay(thirty, one, 0.5, Duration.ofSeconds(5)))
        .isEqualTo(Duration.ofSeconds(15));
    assertThat(HashiCorpVaultSession.renewalDelay(thirty, one, 0.5, Duration.ofSeconds(25)))
        .isEqualTo(Duration.ZERO);
    assertThat(
            HashiCorpVaultSession.renewalDelay(
                Duration.ofSeconds(4), one, 0.5, Duration.ofMillis(3500)))
        .isEqualTo(Duration.ZERO);
  }

  private static Set<Thread> sessionThreads() {
    return Thread.getAllStackTraces().keySet().stream()
        .filter(Thread::isAlive)
        .filter(thread -> thread.getName().startsWith("secret-store-hashicorp-vault-session-"))
        .collect(Collectors.toSet());
  }

  private static String auth(final String token, final int lease, final boolean renewable) {
    return "{\"auth\":{\"client_token\":\""
        + token
        + "\",\"lease_duration\":"
        + lease
        + ",\"renewable\":"
        + renewable
        + "}}";
  }

  private static List<StubVault.Request> requestsTo(final StubVault vault, final String path) {
    return vault.requests().stream().filter(request -> request.rawPath().equals(path)).toList();
  }

  private static TestConfig tokenFromEnvironment(final StubVault vault) {
    final var config = TestConfig.at(vault.address("http"));
    config.tokenFile = null;
    config.tokenEnv = "TOKEN";
    return config;
  }

  /** Waits until reads go out with {@code token}, without relying on which client came first. */
  private static void awaitServing(
      final StubVault vault, final Running session, final String token) {
    await()
        .atMost(PATIENCE)
        .untilAsserted(
            () -> {
              session.client().logical().read("secret/a");
              assertThat(vault.requests().getLast().header(TOKEN_HEADER)).containsExactly(token);
            });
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
    return started(
        config, environment, minDelay, maxDelay, HashiCorpVaultSession.REFUSED_RETRY_DELAY);
  }

  private static Running started(
      final TestConfig config,
      final Map<String, String> environment,
      final Duration minDelay,
      final Duration maxDelay,
      final Duration refusedDelay) {
    return started(
        config,
        (Function<String, @Nullable String>) environment::get,
        minDelay,
        maxDelay,
        refusedDelay);
  }

  private static Running started(
      final TestConfig config,
      final Function<String, @Nullable String> environment,
      final Duration minDelay,
      final Duration maxDelay,
      final Duration refusedDelay) {
    final var built = config.build();
    final var clients = new HashiCorpVaultClients(built);
    final var session =
        new HashiCorpVaultSession(built, clients, environment, minDelay, maxDelay, refusedDelay);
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

  /**
   * The value of the secret_id variable, read by read: the script, then its last value for good.
   * Each read notes how many requests Vault had by then, so a test can tell which read sent what
   * without relying on timing.
   */
  private static final class ScriptedReads implements Function<String, @Nullable String> {
    private final StubVault vault;
    private final List<@Nullable String> script;
    private final List<Integer> requestsAtRead = new CopyOnWriteArrayList<>();

    private ScriptedReads(final StubVault vault, final @Nullable String... script) {
      this.vault = vault;
      this.script = new CopyOnWriteArrayList<>(Arrays.asList(script));
    }

    @Override
    public @Nullable String apply(final String name) {
      final var read = requestsAtRead.size();
      requestsAtRead.add(vault.requests().size());
      return script.get(Math.min(read, script.size() - 1));
    }

    private int count() {
      return requestsAtRead.size();
    }

    /** From now on, the variable holds {@code value}. */
    private void thenRead(final @Nullable String value) {
      script.add(value);
    }

    private int requestsAtRead(final int read) {
      return requestsAtRead.get(read);
    }
  }
}
