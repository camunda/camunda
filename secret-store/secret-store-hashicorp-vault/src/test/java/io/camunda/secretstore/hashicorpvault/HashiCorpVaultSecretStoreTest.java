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

import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultSecretStoreTest {

  @TempDir private Path tempDir;

  @Test
  void shouldFanOutOneNamePerCallWhenEveryReferenceIsItsOwnEntry() {
    // when
    try (final var store =
        HashiCorpVaultSecretStore.fromConfig(
            "default", "default", config(null, null), new SimpleMeterRegistry())) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(1);
    }
  }

  @Test
  void shouldCoverEveryNameInOneCallInContainerMode() {
    // when
    try (final var store =
        HashiCorpVaultSecretStore.fromConfig(
            "default", "default", config("camunda-secrets", null), new SimpleMeterRegistry())) {

      // then
      assertThat(store.namesPerCall()).isEqualTo(Integer.MAX_VALUE);
    }
  }

  @Test
  void shouldListNoNamesUntilListingIsImplemented() {
    // given
    try (final var store = signedInStore("token-1", null)) {

      // when
      await()
          .untilAsserted(
              () -> assertThatCode(() -> store.resolve(Set.of())).doesNotThrowAnyException());

      // then
      assertThat(store.list()).isEmpty();
    }
  }

  @Test
  void shouldReportEveryNameAsNotFoundInContainerModeUntilItIsImplemented() {
    // given
    try (final var store = signedInStore("token-1", "camunda-secrets")) {
      await()
          .untilAsserted(
              () -> assertThatCode(() -> store.resolve(Set.of())).doesNotThrowAnyException());

      // when
      final var results = store.resolve(Set.of("a", "b"));

      // then
      assertThat(results).containsOnlyKeys("a", "b");
      assertThat(results.values())
          .allSatisfy(
              result ->
                  assertThat(result)
                      .isInstanceOfSatisfying(
                          Failed.class,
                          failed ->
                              assertThat(failed.code()).isEqualTo(SecretErrorCode.NOT_FOUND)));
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
    final var logged = new CopyOnWriteArrayList<String>();
    final var sessionLog = (Logger) LogManager.getLogger(HashiCorpVaultSession.class);
    final var appender = messageCollector(logged);
    appender.start();
    sessionLog.addAppender(appender);
    final var levelBefore = sessionLog.getLevel();
    sessionLog.setLevel(Level.WARN);
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"sealed\"]}");
        final var ignored1 = fromConfigAt(vault, "tenant-a", "store-one");
        final var ignored2 = fromConfigAt(vault, "tenant-b", "store-two")) {

      // when
      await().atMost(Duration.ofSeconds(10)).until(() -> logged.size() >= 2);

      // then: a line says which store of which tenant failed, not only the shared address
      final var address = "for '" + vault.address("http") + "'";
      assertThat(logged)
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
    } finally {
      sessionLog.setLevel(levelBefore);
      sessionLog.removeAppender(appender);
      appender.stop();
    }
  }

  private static HashiCorpVaultSecretStore fromConfigAt(
      final StubVault vault, final String tenant, final String store) {
    return HashiCorpVaultSecretStore.fromConfig(
        new StoreIdentity(tenant, store),
        TestConfig.at(vault.address("http")).appRole("r", null, "SECRET_ID").build(),
        name -> "the-secret-id",
        new SimpleMeterRegistry());
  }

  private static AbstractAppender messageCollector(final List<String> into) {
    return new AbstractAppender(
        "test", null, null, true, org.apache.logging.log4j.core.config.Property.EMPTY_ARRAY) {
      @Override
      public void append(final LogEvent event) {
        into.add(event.getMessage().getFormattedMessage());
      }
    };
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
                new SimpleMeterRegistry())) {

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

  /** Never calls {@code resolve} for a name in one-by-one mode: that reads {@code address}. */
  private static HashiCorpVaultSecretStore signedInStore(
      final String token, final @Nullable String containerPath) {
    final var config = TestConfig.valid();
    config.containerPath = containerPath;
    config.tokenFile = null;
    config.tokenEnv = "TOKEN";
    return HashiCorpVaultSecretStore.fromConfig(
        StoreIdentity.DEFAULT, config.build(), name -> token, new SimpleMeterRegistry());
  }

  private static HashiCorpVaultStoreConfig config(
      final @Nullable String containerPath, final @Nullable String caBundlePath) {
    final var config = TestConfig.valid().kubernetes("camunda");
    config.containerPath = containerPath;
    config.caBundlePath = caBundlePath;
    return config.build();
  }
}
