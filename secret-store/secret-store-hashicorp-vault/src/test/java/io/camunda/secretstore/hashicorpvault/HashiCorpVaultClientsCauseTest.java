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
import static org.assertj.core.api.Assertions.catchThrowable;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultClients.Context;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.rest.RestException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.ServerSocket;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.nio.file.Path;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** What an operator reads when a call to Vault fails, per kind of call and per kind of failure. */
final class HashiCorpVaultClientsCauseTest {

  private static final String CANARY = "canary-secret-id-token-jwt";
  private static final String TLS_HINT =
      "check that address matches the server certificate and that its issuer is trusted"
          + " (ca-bundle-path, or the JVM trust store when it is not set)";

  @TempDir private Path tempDir;

  // the driver wraps an I/O failure in a RestException, inside the VaultException
  private static VaultException wrapped(final Throwable failure) {
    return new VaultException(restException(failure));
  }

  private static RestException restException(final Throwable failure) {
    // the driver's constructors are not public
    try {
      final var constructor = RestException.class.getDeclaredConstructor(Throwable.class);
      constructor.setAccessible(true);
      return constructor.newInstance(failure);
    } catch (final ReflectiveOperationException e) {
      throw new AssertionError("the driver no longer wraps a failure in a RestException", e);
    }
  }

  private static HashiCorpVaultClients clients(final TestConfig config) {
    return new HashiCorpVaultClients(config.build());
  }

  @Test
  void shouldNameTheFailureUnderTheDriversWrappersForARead() {
    // given
    final var failure = wrapped(new IOException("reset", new EOFException()));

    // when
    final var text = HashiCorpVaultClients.describe(failure);

    // then: not RestException, which says nothing
    assertThat(text).isEqualTo("no usable answer (IOException)");
  }

  @Test
  void shouldKeepTheStatusAloneForAReadWhateverTheStatus() {
    // when, then: reads are mapped by their caller, so the 503 carries no hint
    assertThat(HashiCorpVaultClients.describe(new VaultException("x", 503))).isEqualTo("HTTP 503");
    assertThat(HashiCorpVaultClients.describe(new VaultException("x", 403))).isEqualTo("HTTP 403");
  }

  @Test
  void shouldNotLoopOnACauseThatPointsBackAtItsOwner() {
    // given
    final var loop = new IOException("loop");
    final var wrapper = restException(loop);
    final var exception = new VaultException(wrapper);
    loop.initCause(wrapper);

    // when, then
    assertThat(HashiCorpVaultClients.describe(exception))
        .isEqualTo("no usable answer (IOException)");
  }

  @Test
  void shouldSayUnreachableForAConnectionThatCannotBeMade() {
    // given
    try (final var clients = clients(TestConfig.valid())) {

      // when, then
      for (final var context : Context.values()) {
        assertThat(clients.describe(context, wrapped(new ConnectException("refused"))))
            .isEqualTo("unreachable (ConnectException)");
      }
    }
  }

  @Test
  void shouldSayNoAnswerForATimeoutOfTheDriver() {
    // given
    try (final var clients = clients(TestConfig.valid())) {

      // when, then: a connect timeout is one, too
      assertThat(clients.describe(Context.SIGN_IN, wrapped(new HttpTimeoutException("slow"))))
          .isEqualTo("no answer within the call timeout (HttpTimeoutException)");
      assertThat(clients.describe(Context.RENEW, wrapped(new HttpConnectTimeoutException("slow"))))
          .isEqualTo("no answer within the call timeout (HttpConnectTimeoutException)");
    }
  }

  @Test
  void shouldNotCallAResetUnreachable() {
    // given
    try (final var clients = clients(TestConfig.valid())) {

      // when, then: the connection was made, so only the kind of failure is known
      assertThat(clients.describe(Context.SIGN_IN, wrapped(new IOException("reset"))))
          .isEqualTo("no usable answer (IOException)");
    }
  }

  @Test
  void shouldNameTlsWheneverAnSslFailureIsInTheChainWithoutPickingACause() {
    // given: an SSLException can be a certificate that does not match, an issuer that is not
    // trusted, an expired certificate, or a server that does not speak TLS
    final var failure = new IOException("outer", new SSLHandshakeException("PKIX failed"));
    try (final var clients = clients(TestConfig.valid())) {

      // when, then
      assertThat(clients.describe(Context.LOOKUP, wrapped(failure)))
          .isEqualTo("TLS handshake failed (SSLHandshakeException): " + TLS_HINT);
    }
  }

  @Test
  void shouldAddTheMeaningOfAStatusToTheCallThatGotIt() {
    // given
    try (final var appRole = clients(TestConfig.valid().appRole("r", null, "E"));
        final var token = clients(TestConfig.valid())) {

      // when, then: a refused sign-in
      for (final int status : new int[] {400, 401, 403}) {
        assertThat(appRole.describe(Context.SIGN_IN, new VaultException("x", status)))
            .isEqualTo("HTTP " + status + ": Vault rejected the credential");
      }
      // a refused renewal: the token is gone, or it is valid but its policy forbids renewing it
      assertThat(appRole.describe(Context.RENEW, new VaultException("x", 403)))
          .isEqualTo(
              "HTTP 403: Vault no longer accepts the token (expired or revoked), or its policy"
                  + " lacks update on auth/token/renew-self");
      // the lookup of a token: for the token method the likely cause is the token itself
      assertThat(appRole.describe(Context.LOOKUP, new VaultException("x", 403)))
          .isEqualTo(
              "HTTP 403: the token is not accepted (revoked, ended, or its policy lacks"
                  + " auth/token/lookup-self); reads may still work");
      assertThat(token.describe(Context.LOOKUP, new VaultException("x", 403)))
          .isEqualTo(
              "HTTP 403: Vault rejected the token (expired, revoked, or its policy lacks"
                  + " auth/token/lookup-self); the token method sends it as it is");
      assertThat(appRole.describe(Context.LOOKUP, new VaultException("x", 200)))
          .isEqualTo("HTTP 200: the answer holds no token id");
    }
  }

  @Test
  void shouldGiveTheSameHintForA503OfEveryCallButNotOfARead() {
    // given
    try (final var clients = clients(TestConfig.valid())) {

      // when, then
      for (final var context : Context.values()) {
        assertThat(clients.describe(context, new VaultException("x", 503)))
            .isEqualTo("HTTP 503: " + HashiCorpVaultClients.SEALED_OR_NOT_READY);
      }
      assertThat(HashiCorpVaultClients.describe(new VaultException("x", 503)))
          .isEqualTo("HTTP 503");
    }
  }

  @Test
  void shouldLeaveAnyOtherStatusAloneAndNotGuessAMeaning() {
    // given
    try (final var clients = clients(TestConfig.valid())) {

      // when, then: a standby (429, 473) and a renewal that is not refused with 403
      assertThat(clients.describe(Context.SIGN_IN, new VaultException("x", 429)))
          .isEqualTo("HTTP 429");
      assertThat(clients.describe(Context.RENEW, new VaultException("x", 401)))
          .isEqualTo("HTTP 401");
      assertThat(clients.describe(Context.LOOKUP, new VaultException("x", 473)))
          .isEqualTo("HTTP 473");
    }
  }

  @Test
  void shouldReportAnUnreachableVaultWhenNothingListensAtTheAddress() throws Exception {
    // given
    final int port;
    try (final var socket = new ServerSocket(0)) {
      port = socket.getLocalPort();
    }
    try (final var clients =
        clients(TestConfig.at("http://127.0.0.1:" + port).appRole("r", null, "E"))) {

      // when, then
      assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage(
              "HashiCorp Vault is unavailable: cannot sign in with AppRole: unreachable"
                  + " (ConnectException)")
          .hasNoCause();
    }
  }

  @Test
  void shouldReportATlsFailureWhenTheCaBundleDoesNotVouchForTheServer() throws Exception {
    // given
    final var served = TestCertificate.generate(tempDir);
    final var trusted = TestCertificate.generate(tempDir);
    try (final var vault = StubVault.https(served)) {
      final var config = TestConfig.at(vault.address("https")).appRole("r", null, "E");
      config.caBundlePath = trusted.writePem(tempDir).toString();
      try (final var clients = clients(config)) {

        // when, then
        assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessage(
                "HashiCorp Vault is unavailable: cannot sign in with AppRole: TLS handshake"
                    + " failed (SSLHandshakeException): "
                    + TLS_HINT)
            .hasNoCause();
      }
    }
  }

  @Test
  void shouldNotCallAConnectionThatIsClosedByVaultUnreachable() throws Exception {
    // given: a server that accepts a connection and closes it
    try (final var server = new ServerSocket(0)) {
      final var accepting =
          Thread.ofVirtual()
              .start(
                  () -> {
                    try {
                      while (!server.isClosed()) {
                        server.accept().close();
                      }
                    } catch (final IOException e) {
                      // the server socket was closed: the test is over
                    }
                  });
      try (final var clients =
          clients(
              TestConfig.at("http://127.0.0.1:" + server.getLocalPort()).appRole("r", null, "E"))) {

        // when, then
        assertThatThrownBy(() -> clients.loginWithAppRole("r", "s"))
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessage(
                "HashiCorp Vault is unavailable: cannot sign in with AppRole: no usable answer"
                    + " (IOException)");
      } finally {
        server.close();
        accepting.join();
      }
    }
  }

  @Test
  void shouldHoldNothingOfVaultsAnswerInAnyCallThatFails() throws Exception {
    // given: Vault refuses, errs and seals, and every answer echoes what the store sent
    for (final int status : new int[] {403, 500, 503}) {
      try (final var vault =
              StubVault.http()
                  .answering(status, "{\"errors\":[\"bad " + CANARY + " for " + CANARY + "\"]}");
          final var clients =
              clients(TestConfig.at(vault.address("http")).appRole("r", null, "E"))) {
        final var client = clients.create(CANARY);

        // when
        final var signIn = catchThrowable(() -> clients.loginWithAppRole("r", CANARY));
        final var renewal = catchThrowable(() -> clients.renew(client));
        final var lookup = catchThrowable(() -> clients.lookupSelf(client));

        // then: what an operator reads, and nothing a caller could log by accident
        assertThat(signIn).isInstanceOf(RuntimeException.class).hasNoCause();
        assertThat(renewal).isInstanceOf(SecretStoreUnavailableException.class).hasNoCause();
        assertThat(signIn.getMessage()).doesNotContain(CANARY);
        assertThat(renewal.getMessage()).doesNotContain(CANARY);
        assertThat(lookup).isInstanceOf(VaultException.class);
        assertThat(clients.describe(Context.LOOKUP, (VaultException) lookup))
            .doesNotContain(CANARY)
            .startsWith("HTTP " + status);
      }
    }
  }
}
