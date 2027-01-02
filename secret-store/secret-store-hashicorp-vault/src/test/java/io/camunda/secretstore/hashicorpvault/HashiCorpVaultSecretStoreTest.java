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
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultSecretStoreTest {

  private static final String REVOKE = "/v1/auth/token/revoke-self";

  @TempDir private Path tempDir;

  @Test
  void shouldFanOutOneNamePerCallWhenEveryReferenceIsItsOwnEntry() {
    // when
    try (final var store =
        HashiCorpVaultSecretStore.fromConfig(
            StoreIdentity.DEFAULT,
            config(null, null),
            System::getenv,
            new SimpleMeterRegistry(),
            StartupCheck.NONE)) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(1);
    }
  }

  @Test
  void shouldCoverEveryNameInOneCallInContainerMode() {
    // when
    try (final var store =
        HashiCorpVaultSecretStore.fromConfig(
            StoreIdentity.DEFAULT,
            config("camunda-secrets", null),
            System::getenv,
            new SimpleMeterRegistry(),
            StartupCheck.NONE)) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(Integer.MAX_VALUE);
    }
  }

  @Test
  void shouldListNoNamesUntilListingIsImplemented() {
    for (final var containerPath : new String[] {null, "camunda-secrets"}) {
      // given
      try (final var store = signedInStore("token-1", containerPath)) {

        // when
        await()
            .untilAsserted(
                () -> assertThatCode(() -> store.resolve(Set.of())).doesNotThrowAnyException());

        // then
        assertThat(store.list()).as("container-path " + containerPath).isEmpty();
      }
    }
  }

  @Test
  void shouldRefuseToBuildWithACaBundleWithNoCertificate() throws Exception {
    // given
    final var empty = Files.writeString(tempDir.resolve("empty.pem"), "");

    // when
    assertThatThrownBy(
            () ->
                HashiCorpVaultSecretStore.fromConfig(
                    "default",
                    "default",
                    config(null, empty.toString()),
                    new SimpleMeterRegistry()))
        // then
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ca-bundle-path");
  }

  @Test
  void shouldStopCallingVaultOnceClosed() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(TestConfig.at(vault.address("http")).build())) {
      final var config = TestConfig.at(vault.address("http")).build();
      final var session = new HashiCorpVaultSession(config, clients, name -> null);
      final var store =
          new HashiCorpVaultSecretStore(
              new OneByOneSecretResolver(config, clients, session), clients, session);
      final var client = clients.create("store-token");

      // when
      store.close();

      // then
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          .isInstanceOf(Exception.class);
      assertThat(vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldNameTheStoreAndPhysicalTenantInLogLinesAndThreads() throws Exception {
    // given: two stores of different tenants on one Vault address, which refuses their sign-in
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.WARN);
        final var ignored1 = fromConfigAt(vault, "tenant-a", "store-one");
        final var ignored2 = fromConfigAt(vault, "tenant-b", "store-two")) {

      // when
      await().atMost(Duration.ofSeconds(10)).until(() -> log.messagesAt(Level.WARN).size() >= 2);

      // then: a line says which store of which tenant failed, not only the shared address
      final var address = "for '" + vault.address("http") + "'";
      assertThat(log.messagesAt(Level.WARN))
          .anySatisfy(
              line ->
                  assertThat(line)
                      .contains("store 'store-one' of physical tenant 'tenant-a' " + address))
          .anySatisfy(
              line ->
                  assertThat(line)
                      .contains("store 'store-two' of physical tenant 'tenant-b' " + address));
      // and so does a thread dump, for the thread that signs in
      assertThat(Thread.getAllStackTraces().keySet())
          .extracting(Thread::getName)
          .contains(
              "secret-store-hashicorp-vault-session-tenant-a-store-one",
              "secret-store-hashicorp-vault-session-tenant-b-store-two");
    }
  }

  @Test
  void shouldCheckAtStartupThatVaultAcceptsTheToken(@TempDir final Path secretIds)
      throws Exception {
    // given: a Vault that signs in and accepts the token
    final var secretId = Files.writeString(secretIds.resolve("secret-id"), "the-secret-id");
    try (final var vault = StubVault.http();
        final var log = LogCapturer.capturing(StartupCheck.class, Level.INFO)) {
      final var config =
          TestConfig.at(vault.address("http")).appRole("r", secretId.toString(), null);

      // when: the store is built the way dist builds it
      try (final var store =
          HashiCorpVaultSecretStore.fromConfig(
              "the-tenant", "the-store", config.build(), new SimpleMeterRegistry())) {

        // then: it has signed in and asked Vault about the token by the time it is returned
        assertThat(vault.requests())
            .extracting(StubVault.Request::rawPath)
            .containsExactly("/v1/auth/approle/login", "/v1/auth/token/lookup-self");
        assertThat(log.messagesAt(Level.INFO)).singleElement();
      }
    }
  }

  @Test
  void shouldCloseWhatItBuiltAndKeepTheFailureWhenTheStartupCheckThrows() throws Exception {
    // given: a startup check that throws, as an Error or a bug in it would
    final var failure = new IllegalStateException("the check failed");
    final var session = new AtomicReference<HashiCorpVaultSession>();
    final var clients = new AtomicReference<HashiCorpVaultClients>();
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http()) {
      final var config = TestConfig.at(vault.address("http")).appRole("r", null, "SECRET").build();

      // when
      assertThatThrownBy(
              () ->
                  HashiCorpVaultSecretStore.fromConfig(
                      new StoreIdentity("tenant-x", "store-y"),
                      config,
                      name -> "the-secret-id",
                      registry,
                      (startedSession, startedClients, ignoredConfig, identity) -> {
                        session.set(startedSession);
                        clients.set(startedClients);
                        throw failure;
                      }))
          // then: the caller gets the failure itself, not a wrapper
          .isSameAs(failure);

      // and nothing is left running: the store was never returned, so nobody else could close it
      assertThatThrownBy(() -> session.get().client())
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("closed");
      assertThatThrownBy(() -> clients.get().bounded("check", () -> "unused"))
          .isInstanceOf(SecretStoreUnavailableException.class);
      assertThat(registry.getMeters()).as("meters of a store that was never returned").isEmpty();
      await()
          .atMost(Duration.ofSeconds(10))
          .untilAsserted(
              () ->
                  assertThat(Thread.getAllStackTraces().keySet())
                      .extracting(Thread::getName)
                      .noneMatch(name -> name.contains("tenant-x-store-y")));
    }
  }

  @Test
  void shouldRevokeItsTokenAndRemoveItsMetersWhenClosed() throws Exception {
    // given: a store that signed in, so it holds a token and has registered its meters
    final var registry = new SimpleMeterRegistry();
    try (final var vault = StubVault.http().answering(REVOKE, 204, "");
        final var store = signedInStoreAt(vault, registry)) {
      assertThat(registry.getMeters()).as("meters while open").hasSize(3);

      // when
      store.close();

      // then
      assertThat(revocations(vault)).as("requests to revoke the token").hasSize(1);
      assertThat(registry.getMeters()).as("meters left after close").isEmpty();
    }
  }

  @Test
  void shouldFinishRevokingWhenClosedAgainWhileItRuns() throws Exception {
    // given: a slow revocation that the first close is waiting for
    try (final var vault =
            StubVault.http()
                .answering(REVOKE, 204, "")
                .delayingAnswers(REVOKE, Duration.ofSeconds(1));
        final var store = signedInStoreAt(vault, new SimpleMeterRegistry());
        final var log = LogCapturer.capturing(HashiCorpVaultSession.class, Level.DEBUG)) {
      final var first = CompletableFuture.runAsync(store::close);
      await().atMost(Duration.ofSeconds(10)).until(() -> !revocations(vault).isEmpty());

      // when: a second close, which must not shut the clients down under the revocation
      store.close();

      // then
      first.get(10, TimeUnit.SECONDS);
      assertThat(log.messagesAt(Level.DEBUG))
          .anyMatch(message -> message.contains("revoked its token"))
          .noneMatch(message -> message.contains("could not revoke its token"));
    }
  }

  private static List<StubVault.Request> revocations(final StubVault vault) {
    return vault.requests().stream().filter(r -> r.rawPath().startsWith(REVOKE)).toList();
  }

  /** A store that has signed in, with an identity no other test's threads share. */
  private static HashiCorpVaultSecretStore signedInStoreAt(
      final StubVault vault, final MeterRegistry registry) {
    final var store =
        HashiCorpVaultSecretStore.fromConfig(
            new StoreIdentity("tenant-r", "store-r"),
            TestConfig.at(vault.address("http")).appRole("r", null, "SECRET_ID").build(),
            name -> "the-secret-id",
            registry,
            StartupCheck.NONE);
    try {
      await()
          .atMost(Duration.ofSeconds(10))
          .ignoreException(SecretStoreUnavailableException.class)
          .untilAsserted(() -> store.resolve(Set.of()));
    } catch (final Throwable e) {
      store.close();
      throw e;
    }
    return store;
  }

  private static HashiCorpVaultSecretStore fromConfigAt(
      final StubVault vault, final String tenant, final String store) {
    return HashiCorpVaultSecretStore.fromConfig(
        new StoreIdentity(tenant, store),
        TestConfig.at(vault.address("http")).appRole("r", null, "SECRET_ID").build(),
        name -> "the-secret-id",
        new SimpleMeterRegistry(),
        StartupCheck.NONE);
  }

  @Test
  void shouldReportUnavailableUntilSignedIn() throws Exception {
    // given: Vault is sealed, so signing in keeps failing
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var store =
            HashiCorpVaultSecretStore.fromConfig(
                StoreIdentity.DEFAULT,
                TestConfig.at(vault.address("http")).appRole("r", null, "SECRET_ID").build(),
                name -> "the-secret-id",
                new SimpleMeterRegistry(),
                StartupCheck.NONE)) {

      // when / then: never a NullPointerException
      assertThatThrownBy(() -> store.resolve(Set.of("a")))
          .isInstanceOf(SecretStoreUnavailableException.class);
      assertThatThrownBy(store::list).isInstanceOf(SecretStoreUnavailableException.class);

      // and once Vault is unsealed, the store recovers by itself. A second sign-in request proves
      // the first was refused, so the store really goes from unavailable to available
      await().atMost(Duration.ofSeconds(10)).until(() -> vault.requests().size() >= 2);
      vault.answering(200, StubVault.OK_BODY);
      await()
          .atMost(Duration.ofSeconds(10))
          .ignoreException(SecretStoreUnavailableException.class)
          .untilAsserted(() -> store.resolve(Set.of("a")));
    }
  }

  /** Never calls {@code resolve} for a name: that reads {@code address}. */
  private static HashiCorpVaultSecretStore signedInStore(
      final String token, final @Nullable String containerPath) {
    final var config = TestConfig.valid();
    config.containerPath = containerPath;
    config.tokenFile = null;
    config.tokenEnv = "TOKEN";
    return HashiCorpVaultSecretStore.fromConfig(
        StoreIdentity.DEFAULT,
        config.build(),
        name -> token,
        new SimpleMeterRegistry(),
        StartupCheck.NONE);
  }

  private static HashiCorpVaultStoreConfig config(
      final @Nullable String containerPath, final @Nullable String caBundlePath) {
    final var config = TestConfig.valid().kubernetes("camunda");
    config.containerPath = containerPath;
    config.caBundlePath = caBundlePath;
    return config.build();
  }
}
