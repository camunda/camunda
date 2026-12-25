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

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.github.jopenlibs.vault.VaultException;
import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLHandshakeException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class HashiCorpVaultClientsTest {

  // the JDK server keeps header names with only their first letter upper case
  private static final String TOKEN_HEADER = "X-vault-token";
  private static final String NAMESPACE_HEADER = "X-vault-namespace";

  @TempDir private Path tempDir;

  @Test
  void shouldIgnoreTheHostsVaultEnvironment() throws Exception {
    // given: the test task sets these, as on a host where someone ran `vault login`. VAULT_TOKEN
    // shadows ~/.vault-token in the driver, so this also covers the file.
    assertThat(System.getenv())
        .as("VAULT_* variables set by the surefire/Gradle test configuration of this module")
        .containsEntry("VAULT_ADDR", "http://127.0.0.1:9")
        .containsEntry("VAULT_TOKEN", "host-vault-token")
        .containsEntry("VAULT_SSL_CERT", "/nonexistent/host-vault-ca.pem");
    try (final var vault = StubVault.http();
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {

      // when
      final var response = clients.create(null).logical().read(clients.fullPath("api-key"));

      // then: the store's own address was called, without any token
      assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
      assertThat(vault.requests())
          .singleElement()
          .satisfies(request -> assertThat(request.hasHeader(TOKEN_HEADER)).isFalse());
    }
  }

  @Test
  void shouldNotFallBackToTheHostsVaultAddr() {
    // given: the driver treats a blank address as unset, and would then read VAULT_ADDR
    assertThat(System.getenv()).containsKey("VAULT_ADDR");
    final var config = TestConfig.at("");

    // when
    assertThatThrownBy(config::build)
        // then: a blank address never reaches the clients
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessage("address must be set");
  }

  @Test
  void shouldSendOnlyTheTokenItWasGiven() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {

      // when
      clients.create("store-token").logical().read(clients.fullPath("api-key"));

      // then
      assertThat(vault.requests())
          .singleElement()
          .satisfies(
              request -> assertThat(request.header(TOKEN_HEADER)).containsExactly("store-token"));
    }
  }

  @Test
  void shouldSendTheNamespaceWithEveryCall() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(
                withNamespace(config(vault.address("http")), "team-a/prod"))) {

      // when: signing in, reading and listing
      clients.create(null).auth().loginByAppRole("approle", "role-id", "secret-id");
      final var signedIn = clients.create("store-token");
      signedIn.logical().read(clients.fullPath("api-key"));
      signedIn.logical().list(clients.fullPath(""));

      // then
      assertThat(vault.requests())
          .hasSize(3)
          .allSatisfy(
              request ->
                  assertThat(request.header(NAMESPACE_HEADER)).containsExactly("team-a/prod"));
    }
  }

  @Test
  void shouldSendNoNamespaceWhenNoneIsConfigured() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {

      // when
      clients.create("store-token").logical().read(clients.fullPath("api-key"));

      // then
      assertThat(vault.requests())
          .singleElement()
          .satisfies(request -> assertThat(request.hasHeader(NAMESPACE_HEADER)).isFalse());
    }
  }

  @Test
  void shouldShareOneConnectionPoolAcrossClients() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {

      // when: two clients, as after signing in again, read one after the other
      clients.create("first-token").logical().read(clients.fullPath("api-key"));
      clients.create("second-token").logical().read(clients.fullPath("api-key"));

      // then: the second read reused the first one's connection
      final var requests = vault.requests();
      assertThat(requests).hasSize(2);
      assertThat(requests.get(1).clientPort()).isEqualTo(requests.get(0).clientPort());
    }
  }

  @Test
  void shouldSpeakHttp11WithoutAskingToUpgrade() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {

      // when
      clients.create("store-token").logical().read(clients.fullPath("api-key"));

      // then: Vault Agent fails proxying h2c, so no upgrade to HTTP/2 is offered
      assertThat(vault.requests())
          .singleElement()
          .satisfies(
              request -> {
                assertThat(request.protocol()).isEqualTo("HTTP/1.1");
                assertThat(request.hasHeader("Upgrade")).isFalse();
              });
    }
  }

  @Test
  void shouldSendEveryPathSegmentAsWritten() throws Exception {
    // given
    try (final var vault = StubVault.http();
        final var clients =
            new HashiCorpVaultClients(withMount(config(vault.address("http")), "kv/team a"))) {

      // when
      clients.create("store-token").logical().read(clients.fullPath("camunda/a b?c#d%e/ü"));

      // then: KV version 2 reads under data/, right after the two segments of the mount
      assertThat(vault.requests())
          .singleElement()
          .satisfies(
              request ->
                  assertThat(request.rawPath())
                      .isEqualTo("/v1/kv/team%20a/data/camunda/a%20b%3Fc%23d%25e/%C3%BC"));
    }
  }

  @Test
  void shouldCallVaultOnceWhenItFails() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(503, "{\"errors\":[\"Vault is sealed\"]}");
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {
      final var client = clients.create("store-token");

      // when
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          .isInstanceOf(VaultException.class);

      // then: the engine's scheduler retries, not the driver
      assertThat(vault.requests()).hasSize(1);
    }
  }

  @Test
  void shouldTimeOutWhenVaultDoesNotAnswer() throws Exception {
    // given: a sub-second call timeout, which the driver can only take in whole seconds
    try (final var vault = StubVault.http().hanging();
        final var clients =
            new HashiCorpVaultClients(
                withCallTimeout(config(vault.address("http")), Duration.ofMillis(200)))) {
      final var client = clients.create("store-token");
      final long start = System.nanoTime();

      // when
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          // then
          .isInstanceOf(VaultException.class)
          .hasRootCauseInstanceOf(HttpTimeoutException.class);
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldBoundAWholeCallEvenWhenTheBodyNeverEnds() throws Exception {
    // given: Vault sends the headers at once and then stalls, which the driver's own timeout does
    // not cover
    try (final var vault = StubVault.http().stallingBody();
        final var clients =
            new HashiCorpVaultClients(
                withCallTimeout(config(vault.address("http")), Duration.ofMillis(500)))) {
      final var client = clients.create("store-token");
      final long start = System.nanoTime();

      // when
      assertThatThrownBy(
              () -> clients.bounded("read", () -> client.logical().read(clients.fullPath("a"))))
          // then
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("did not read within the call timeout");
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldHandOverTheDriversOwnFailureFromABoundedCall() throws Exception {
    // given
    try (final var vault = StubVault.http().answering(500, "{\"errors\":[\"boom\"]}");
        final var clients = new HashiCorpVaultClients(config(vault.address("http")))) {
      final var client = clients.create("store-token");

      // when
      assertThatThrownBy(
              () -> clients.bounded("read", () -> client.logical().read(clients.fullPath("a"))))
          // then: the caller can still classify it
          .isInstanceOfSatisfying(
              VaultException.class, e -> assertThat(e.getHttpStatusCode()).isEqualTo(500));
    }
  }

  @Test
  void shouldRefuseABoundedCallOnceClosed() throws Exception {
    // given
    final var clients = new HashiCorpVaultClients(config("http://localhost:1"));
    clients.close();

    // when
    assertThatThrownBy(() -> clients.bounded("sign in", () -> "never"))
        // then
        .isInstanceOf(SecretStoreUnavailableException.class)
        .hasMessageContaining("closed");
  }

  @Test
  void shouldRoundTheAnswerTimeoutUpToWholeSeconds() {
    // when / then
    assertThat(HashiCorpVaultClients.wholeSecondsRoundedUp(Duration.ofNanos(1))).isEqualTo(1);
    assertThat(HashiCorpVaultClients.wholeSecondsRoundedUp(Duration.ofMillis(999))).isEqualTo(1);
    assertThat(HashiCorpVaultClients.wholeSecondsRoundedUp(Duration.ofSeconds(1))).isEqualTo(1);
    assertThat(HashiCorpVaultClients.wholeSecondsRoundedUp(Duration.ofMillis(1001))).isEqualTo(2);
    assertThat(HashiCorpVaultClients.wholeSecondsRoundedUp(Duration.ofSeconds(5))).isEqualTo(5);
  }

  @Test
  void shouldAbortAnInFlightCallWhenClosed() throws Exception {
    // given: a call Vault never answers, well within its call timeout
    final ExecutorService caller = Executors.newSingleThreadExecutor();
    try (final var vault = StubVault.http().hanging();
        final var clients =
            new HashiCorpVaultClients(
                withCallTimeout(config(vault.address("http")), Duration.ofSeconds(30)))) {
      final var client = clients.create("store-token");
      final var read =
          CompletableFuture.runAsync(
              () -> {
                try {
                  client.logical().read(clients.fullPath("api-key"));
                } catch (final VaultException e) {
                  throw new CompletionException(e);
                }
              },
              caller);
      assertThat(vault.awaitRequest(Duration.ofSeconds(5))).isTrue();
      final long start = System.nanoTime();

      // when
      clients.close();

      // then
      assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(5));
      assertThat(read).failsWithin(Duration.ofSeconds(5));
    } finally {
      caller.shutdownNow();
    }
  }

  @Test
  void shouldTrustTheConfiguredCaBundle() throws Exception {
    // given
    final var certificate = TestCertificate.generate(tempDir);
    try (final var vault = StubVault.https(certificate);
        final var clients =
            new HashiCorpVaultClients(
                withCaBundle(config(vault.address("https")), certificate.writePem(tempDir)))) {

      // when
      final var response =
          clients.create("store-token").logical().read(clients.fullPath("api-key"));

      // then
      assertThat(response.getRestResponse().getStatus()).isEqualTo(200);
      assertThat(response.getData()).containsEntry("value", "stored-value");
    }
  }

  @Test
  void shouldRefuseAServerTheCaBundleDoesNotVouchFor() throws Exception {
    // given: the server's certificate is not the one in the bundle
    final var served = TestCertificate.generate(tempDir);
    final var trusted = TestCertificate.generate(tempDir);
    try (final var vault = StubVault.https(served);
        final var clients =
            new HashiCorpVaultClients(
                withCaBundle(config(vault.address("https")), trusted.writePem(tempDir)))) {
      final var client = clients.create("store-token");

      // when
      assertThatThrownBy(() -> client.logical().read(clients.fullPath("api-key")))
          // then
          .isInstanceOf(VaultException.class)
          .hasStackTraceContaining(SSLHandshakeException.class.getName())
          .hasStackTraceContaining("PKIX path validation failed");
      assertThat(vault.requests()).isEmpty();
    }
  }

  @Test
  void shouldRefuseACaBundleWithNoCertificate() throws IOException {
    // given
    final var empty = Files.writeString(tempDir.resolve("empty.pem"), "");
    final var config = withCaBundle(config("https://localhost:8200"), empty);

    // when
    assertThatThrownBy(() -> new HashiCorpVaultClients(config))
        // then
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ca-bundle-path")
        .hasMessageContaining("holds no PEM certificate");
  }

  @Test
  void shouldRefuseACaBundleThatCannotBeRead() {
    // given
    final var config = withCaBundle(config("https://localhost:8200"), tempDir.resolve("missing"));

    // when
    assertThatThrownBy(() -> new HashiCorpVaultClients(config))
        // then
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("ca-bundle-path");
  }

  private static HashiCorpVaultStoreConfig config(final String address) {
    return TestConfig.at(address).appRole("camunda", "/etc/camunda/vault/secret-id", null).build();
  }

  private static HashiCorpVaultStoreConfig withNamespace(
      final HashiCorpVaultStoreConfig c, final String namespace) {
    return copy(c, namespace, c.kvVersion(), c.mount(), c.caBundlePath(), c.callTimeout());
  }

  private static HashiCorpVaultStoreConfig withMount(
      final HashiCorpVaultStoreConfig c, final String mount) {
    return copy(c, c.namespace(), c.kvVersion(), mount, c.caBundlePath(), c.callTimeout());
  }

  private static HashiCorpVaultStoreConfig withCaBundle(
      final HashiCorpVaultStoreConfig c, final Path caBundle) {
    return copy(c, c.namespace(), c.kvVersion(), c.mount(), caBundle.toString(), c.callTimeout());
  }

  private static HashiCorpVaultStoreConfig withCallTimeout(
      final HashiCorpVaultStoreConfig c, final Duration callTimeout) {
    return copy(c, c.namespace(), c.kvVersion(), c.mount(), c.caBundlePath(), callTimeout);
  }

  private static HashiCorpVaultStoreConfig copy(
      final HashiCorpVaultStoreConfig c,
      final @Nullable String namespace,
      final int kvVersion,
      final String mount,
      final @Nullable String caBundlePath,
      final Duration callTimeout) {
    return new HashiCorpVaultStoreConfig(
        c.address(),
        c.allowInsecure(),
        namespace,
        kvVersion,
        mount,
        c.pathPrefix(),
        c.containerPath(),
        c.field(),
        c.authMethod(),
        c.authMount(),
        c.role(),
        c.secretIdFile(),
        c.secretIdEnv(),
        c.jwtPath(),
        c.tokenFile(),
        c.tokenEnv(),
        caBundlePath,
        callTimeout);
  }
}
