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
  private static final String RENEW = "/v1/auth/token/renew-self";
  private static final String SIGNIN_FAILURES = "camunda.secret.store.signin.failures";
  private static final String RENEWAL_FAILURES = "camunda.secret.store.token.renewal.failures";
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
  void shouldCountARefusedRenewalAndNoSignInThatWorkedAfterIt() throws Exception {
    // given: a token that is renewed once, then Vault starts refusing renewals and signs in again
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        awaitSignedIn(running);
        final var first = running.session().client();

        // when
        vault
            .answering(LOGIN, 200, auth("t2", 3600, true))
            .answering(RENEW, 403, "{\"errors\":[\"permission denied\"]}");
        await().atMost(PATIENCE).until(() -> running.session().client() != first);

        // then: the renewal is counted once, and the sign-in that replaced the token is not a
        // failed sign-in
        assertThat(renewalFailures(registry)).isEqualTo(1.0);
        assertThat(signInFailures(registry)).isZero();
      }
    }
  }

  @Test
  void shouldCountARenewalThatAnswersWithoutATtl() throws Exception {
    // given: the answer reads as a TTL of 0, which the store treats as a failed renewal
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        awaitSignedIn(running);
        final var first = running.session().client();

        // when
        vault.answering(LOGIN, 200, auth("t2", 3600, true)).answering(RENEW, 200, "{}");
        await().atMost(PATIENCE).until(() -> running.session().client() != first);

        // then
        assertThat(renewalFailures(registry)).isEqualTo(1.0);
      }
    }
  }

  @Test
  void shouldCountNoRenewalFailureWhileRenewalsWork() throws Exception {
    // given: a token Vault keeps renewing
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when: it has been renewed twice
      try (final var ignored = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        await()
            .atMost(PATIENCE)
            .until(
                () ->
                    vault.requests().stream().filter(r -> r.rawPath().equals(RENEW)).count() >= 2);

        // then: the counter exists, so a rate() over it has a series to start from
        assertThat(renewalFailures(registry)).isZero();
        assertThat(signInFailures(registry)).isZero();
      }
    }
  }

  @Test
  void shouldFollowTheLeaseOfEachTokenTheStoreHolds() throws Exception {
    // given: a token with a lease of 2 seconds, which Vault's renewal then extends to an hour
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault
          .answering(LOGIN, 200, auth("t1", 2, true))
          .answering(RENEW, 200, auth("t1", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");

      // when
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {

        // then: the gauge follows the renewal, not only the sign-in
        await().atMost(PATIENCE).until(() -> tokenRemaining(registry) > 1000);
        assertThat(tokenRemaining(registry)).isLessThanOrEqualTo(3600);
      }
    }
  }

  @Test
  void shouldForgetTheLeaseOfAnEarlierTokenWhenTheNextOneDoesNotExpire() throws Exception {
    // given: a token that Vault then refuses to renew, and replaces by one that never expires
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault.answering(LOGIN, 200, auth("t1", 1, true)).answering(RENEW, 200, auth("t1", 1, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        awaitSignedIn(running);
        final var first = running.session().client();

        // when
        vault
            .answering(LOGIN, 200, auth("t2", 0, false))
            .answering(RENEW, 403, "{\"errors\":[\"permission denied\"]}");
        await().atMost(PATIENCE).until(() -> running.session().client() != first);

        // then: not the 0 that the first token's lease ran down to. The session now sets the gauge
        // before it shows the client, but this test only catches the opposite order now and then:
        // it reads between the two, which takes a scheduler thread that is slow to get on
        assertThat(tokenRemaining(registry)).isNaN();
      }
    }
  }

  @Test
  void shouldRemoveItsMetersOnceClosed() throws Exception {
    // given
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      vault.answering(LOGIN, 200, auth("t1", 3600, true));
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET");
      try (final var running = started(config, Map.of("SECRET", "s"), registry, MIN_DELAY)) {
        awaitSignedIn(running);
        assertThat(tokenRemaining(registry)).isGreaterThan(3000);
        assertThat(registry.getMeters()).as("meters while open").hasSize(3);

        // when: closed here, and again when the try ends, as a failed assertion would leave it
        running.close();

        // then
        assertThat(registry.getMeters()).as("meters left after close").isEmpty();
      }
    }
  }

  private static double tokenRemaining(final MeterRegistry registry) {
    final var gauge = registry.find("camunda.secret.store.token.remaining").gauge();
    return gauge == null ? Double.NEGATIVE_INFINITY : gauge.value();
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

  private static void awaitSignedIn(final Running running) {
    await()
        .atMost(PATIENCE)
        .ignoreException(SecretStoreUnavailableException.class)
        .untilAsserted(running.session()::client);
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
        awaitSignedIn(running);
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
        awaitSignedIn(running);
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
        awaitSignedIn(running);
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

  private static double renewalFailures(final MeterRegistry registry) {
    final Counter counter = registry.find(RENEWAL_FAILURES).counter();
    return counter == null ? -1 : counter.count();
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
