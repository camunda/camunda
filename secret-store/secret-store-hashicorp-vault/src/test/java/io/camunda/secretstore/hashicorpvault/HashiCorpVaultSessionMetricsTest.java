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
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What the session counts, per outcome of an attempt to sign in. */
final class HashiCorpVaultSessionMetricsTest {

  private static final String LOGIN = "/v1/auth/approle/login";
  private static final String SIGNIN_FAILURES = "camunda.secret.store.signin.failures";
  private static final Duration MIN_DELAY = Duration.ofMillis(10);
  private static final Duration MAX_DELAY = Duration.ofMillis(40);
  private static final Duration PATIENCE = Duration.ofSeconds(10);

  @TempDir private Path tempDir;

  @Test
  void shouldCountEachFailedSignInAndNoneThatWorked() throws Exception {
    // given: Vault is sealed, so every sign-in fails
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {

        // when: it keeps trying, and then works. The stub records a request before it picks the
        // answer, so it is the counted failures that are awaited, not the requests: a request
        // seen here may still be answered 200
        await().atMost(PATIENCE).until(() -> signInFailures(registry) >= 3);
        vault.answering(200, StubVault.OK_BODY);
        await()
            .atMost(PATIENCE)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(running.session()::client);

        // then: one count per refused sign-in, so the one that worked is not among them
        assertThat(signInFailures(registry)).isEqualTo(vault.requests().size() - 1);
        assertThat(signInFailures(registry)).isGreaterThanOrEqualTo(3);
      }
    }
  }

  @Test
  void shouldCountNothingWhenTheFirstSignInWorks() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        await()
            .atMost(PATIENCE)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(running.session()::client);

        // then: the counter exists and reads 0, so a rate() over it has a series to start from
        assertThat(signInFailures(registry)).isZero();
      }
    }
  }

  @Test
  void shouldCountAnAttemptThatWasHeldBackWithoutAskingVault() throws Exception {
    // given: a wrong secret_id in a file, which Vault refused once and is not sent again
    final var secretId = Files.writeString(tempDir.resolve("secret-id"), "wrong");
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http().answering(403, "{\"errors\":[\"denied\"]}")) {
      final var config =
          TestConfig.at(vault.address("http")).appRole("r", secretId.toString(), null);

      // when
      try (final var running = started(config, Map.of(), registry, MIN_DELAY)) {

        // then: the retries that never reached Vault are failed sign-ins all the same, so the
        // rate does not fall to 0 while the store stays out of Vault
        await().atMost(PATIENCE).until(() -> signInFailures(registry) >= 5);
        assertThat(vault.requests())
            .as("Vault was asked once, and the other attempts were held back")
            .hasSize(1);
      }
    }
  }

  @Test
  void shouldCountAnAttemptThatFailedBecauseTheCredentialIsMissing() throws Exception {
    // given: the variable holding the secret_id is not set, so there is nothing to send
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var running = started(config, Map.of(), registry, MIN_DELAY)) {

        // then
        await().atMost(PATIENCE).until(() -> signInFailures(registry) >= 2);
        assertThat(vault.requests()).isEmpty();
      }
    }
  }

  @Test
  void shouldTagTheCounterWithTheStoreAndItsType() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http().answering(503, "{}")) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        await().atMost(PATIENCE).until(() -> signInFailures(registry) >= 1);

        // then: the tags of the Azure store's counter, so one query covers both
        final var counter = registry.get(SIGNIN_FAILURES).counter();
        assertThat(counter.getId().getTag("store")).isEqualTo("the-store");
        assertThat(counter.getId().getTag("storeType")).isEqualTo("hashicorp-vault");
      }
    }
  }

  @Test
  void shouldCountATokenThatCannotBeReplacedAfterA403() throws Exception {
    // given: a token from a file that Vault revoked, which the file still holds
    final var registry = new SimpleMeterRegistry();
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault =
        StubVault.http()
            .answeringForToken("old", 403, "{\"errors\":[\"permission denied\"]}")
            .answeringLookupFor("old", 403)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var running = started(config, Map.of(), registry, MIN_DELAY)) {
        await()
            .atMost(PATIENCE)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(running.session()::client);
        assertThat(signInFailures(registry)).isZero();

        // when: a read is refused, and the token is the same when read again
        assertThatThrownBy(() -> running.session().call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("it has not changed");

        // then: counted, or a revoked token would never alert
        assertThat(signInFailures(registry)).isEqualTo(1);
      }
    }
  }

  @Test
  void shouldCountATokenFileThatCannotBeReadAfterA403() throws Exception {
    // given: a token that Vault revoked, and the file gone when it is read again
    final var registry = new SimpleMeterRegistry();
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault =
        StubVault.http()
            .answeringForToken("old", 403, "{\"errors\":[\"permission denied\"]}")
            .answeringLookupFor("old", 403)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var running = started(config, Map.of(), registry, MIN_DELAY)) {
        await()
            .atMost(PATIENCE)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(running.session()::client);
        Files.delete(tokenFile);

        // when
        assertThatThrownBy(() -> running.session().call("read a secret", read()))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageContaining("cannot read the token from file");

        // then
        assertThat(signInFailures(registry)).isEqualTo(1);
      }
    }
  }

  @Test
  void shouldNotCountATokenThatWasReplacedAfterA403() throws Exception {
    // given: a revoked token, and the file replaced by one Vault accepts
    final var registry = new SimpleMeterRegistry();
    final var tokenFile = Files.writeString(tempDir.resolve("token"), "old");
    try (final var vault =
        StubVault.http()
            .answeringForToken("old", 403, "{\"errors\":[\"permission denied\"]}")
            .answeringLookupFor("old", 403)) {
      final var config = TestConfig.at(vault.address("http"));
      config.tokenFile = tokenFile.toString();
      try (final var running = started(config, Map.of(), registry, MIN_DELAY)) {
        await()
            .atMost(PATIENCE)
            .ignoreException(SecretStoreUnavailableException.class)
            .untilAsserted(running.session()::client);
        Files.writeString(tokenFile, "new");

        // when
        running.session().call("read a secret", read());

        // then
        assertThat(signInFailures(registry)).isZero();
      }
    }
  }

  private static HashiCorpVaultSession.VaultRead read() {
    return vault -> vault.logical().read("secret/a");
  }

  private static double signInFailures(final MeterRegistry registry) {
    final Counter counter = registry.find(SIGNIN_FAILURES).counter();
    return counter == null ? -1 : counter.count();
  }

  private static Running started(
      final TestConfig config,
      final Map<String, String> environment,
      final MeterRegistry registry,
      final Duration minDelay) {
    final var built = config.build();
    final var identity = new StoreIdentity("the-tenant", "the-store");
    final var clients = new HashiCorpVaultClients(built, identity);
    final var session =
        new HashiCorpVaultSession(
            built,
            clients,
            environment::get,
            minDelay,
            MAX_DELAY,
            HashiCorpVaultSession.REFUSED_RETRY_DELAY,
            () -> 0.5,
            identity,
            new HashiCorpVaultMetrics(registry, identity.storeId()));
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
