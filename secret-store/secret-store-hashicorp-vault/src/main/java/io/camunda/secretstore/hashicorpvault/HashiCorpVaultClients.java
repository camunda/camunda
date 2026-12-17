/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.hashicorpvault;

import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.hashicorpvault.CallTimeout.VaultCall;
import io.github.jopenlibs.vault.EnvironmentLoader;
import io.github.jopenlibs.vault.Vault;
import io.github.jopenlibs.vault.VaultConfig;
import io.github.jopenlibs.vault.VaultException;
import java.io.IOException;
import java.io.Serial;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.jspecify.annotations.Nullable;

/**
 * Builds the {@link Vault} clients of one store, all over one shared {@link HttpClient}.
 *
 * <p>The driver keeps the token in its mutable {@link VaultConfig}, so each sign-in gets a new
 * client instead of changing the one other threads are reading through. The {@link HttpClient},
 * with its connection pool and TLS context, is shared by all of them; without it, each sign-in
 * would build its own.
 *
 * <p>The client is configured from the store's settings only:
 *
 * <ul>
 *   <li>The driver's default {@link EnvironmentLoader} falls back to {@code VAULT_ADDR}, {@code
 *       VAULT_TOKEN}, {@code ~/.vault-token}, {@code VAULT_SSL_CERT} and others, which would let a
 *       store reach another server, or sign in as whoever last ran {@code vault login} on the host.
 *       It is replaced by one that reads nothing.
 *   <li>When {@code caBundlePath} is set, exactly the certificates in that PEM file are trusted,
 *       instead of the JVM's CAs.
 *   <li>The namespace, when set, is sent with every call, signing in included.
 *   <li>{@code callTimeout} bounds connecting and the wait for each answer's headers. The driver
 *       takes that timeout in whole seconds only, so it is rounded up: rounding down would turn a
 *       sub-second timeout into 0, which the driver treats as no timeout. Reading an answer's body
 *       is not bounded by it: {@link #bounded} bounds a whole call.
 *   <li>The driver's retry loop is off: it sleeps on the calling thread, and the engine's scheduler
 *       owns retrying an unavailable store.
 * </ul>
 *
 * <p>The driver concatenates paths into the request URL as given, so {@link #fullPath} encodes each
 * segment.
 */
final class HashiCorpVaultClients implements AutoCloseable {

  /** Reads no environment variable and no file, so the driver uses only what it is given. */
  static final EnvironmentLoader NO_ENVIRONMENT = new NoEnvironment();

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  private final HashiCorpVaultStoreConfig config;
  private final HttpClient httpClient;
  private final String address;
  private final int readTimeoutSeconds;
  private final ExecutorService callExecutor =
      Executors.newCachedThreadPool(
          Thread.ofPlatform().daemon().name("secret-store-hashicorp-vault-call-", 0).factory());
  private final CallTimeout callTimeout;

  /**
   * @throws IllegalArgumentException if {@code caBundlePath} is set but cannot be read or holds no
   *     certificate
   */
  HashiCorpVaultClients(final HashiCorpVaultStoreConfig config) {
    this.config = config;
    final var configuredAddress = config.address();
    address =
        configuredAddress.endsWith("/")
            ? configuredAddress.substring(0, configuredAddress.length() - 1)
            : configuredAddress;
    readTimeoutSeconds = wholeSecondsRoundedUp(config.callTimeout());
    final var builder =
        HttpClient.newBuilder()
            // as the driver does for its own clients: Vault Agent fails proxying h2c to https
            .version(Version.HTTP_1_1)
            .connectTimeout(config.callTimeout());
    final var caBundlePath = config.caBundlePath();
    if (caBundlePath != null) {
      builder.sslContext(trustingOnly(caBundlePath));
    }
    httpClient = builder.build();
    callTimeout = new CallTimeout(callExecutor, config.callTimeout());
  }

  /**
   * Runs one call to Vault, bounded as a whole by the store's call timeout, which the driver's own
   * timeout is not: that one ends at the answer's headers.
   *
   * @param what what the call does, for the failure message, e.g. {@code "sign in"}
   * @throws VaultException what the call throws
   * @throws SecretStoreUnavailableException past the call timeout, if the caller is interrupted, or
   *     if the clients are closed
   */
  <T> T bounded(final String what, final VaultCall<T> call) throws VaultException {
    return callTimeout.call(what, call);
  }

  /**
   * Builds a client over the shared {@link HttpClient}.
   *
   * @param token the token to send, or {@code null} for a client that can only sign in
   * @throws SecretStoreUnavailableException if the driver refuses the configuration, such as an
   *     empty mount or a KV version other than 1 or 2
   */
  Vault create(final @Nullable String token) {
    try {
      final var vaultConfig =
          new VaultConfig()
              .environmentLoader(NO_ENVIRONMENT)
              .address(address)
              .prefixPath(config.mount())
              .readTimeout(readTimeoutSeconds)
              .retries(0, 0)
              .httpClient(httpClient);
      if (token != null) {
        vaultConfig.token(token);
      }
      final var namespace = config.namespace();
      if (namespace != null) {
        vaultConfig.nameSpace(namespace);
      }
      return Vault.create(vaultConfig.build(), config.kvVersion());
    } catch (final VaultException | IllegalArgumentException e) {
      throw new SecretStoreUnavailableException("Cannot configure the HashiCorp Vault client", e);
    }
  }

  /**
   * The driver path of an entry: the mount, then the path inside it, with every segment
   * percent-encoded so that it reaches Vault as written.
   *
   * <p>Empty, {@code .} and {@code ..} segments are not refused: Vault resolves {@code ..}, and the
   * driver drops empty segments for KV version 2, so a caller must refuse such paths
   * (camunda/camunda#71205).
   *
   * @param pathInMount the path of the entry inside the mount, segments separated by {@code /}
   */
  String fullPath(final String pathInMount) {
    return encodeSegments(config.mount()) + "/" + encodeSegments(pathInMount);
  }

  /**
   * Stops the shared {@link HttpClient}, aborting calls in flight: {@link HttpClient#close()} would
   * wait for them, and one whose body stalls is bounded by no timeout. Calls still waiting in
   * {@link #bounded} are interrupted.
   */
  @Override
  public void close() {
    callExecutor.shutdownNow();
    httpClient.shutdownNow();
  }

  /** {@code timeout} in whole seconds, rounded up, and at least 1. */
  static int wholeSecondsRoundedUp(final Duration timeout) {
    final long seconds = timeout.getSeconds() + (timeout.getNano() > 0 ? 1 : 0);
    return (int) Math.clamp(seconds, 1, Integer.MAX_VALUE);
  }

  /**
   * Percent-encodes every character of every {@code /}-separated segment except the unreserved ones
   * of RFC 3986 (letters, digits, {@code -}, {@code .}, {@code _} and {@code ~}).
   */
  static String encodeSegments(final String path) {
    final var encoded = new StringBuilder(path.length());
    for (final byte b : path.getBytes(StandardCharsets.UTF_8)) {
      final char c = (char) (b & 0xFF);
      if (c == '/' || isUnreserved(c)) {
        encoded.append(c);
      } else {
        encoded.append('%').append(HEX.toHexDigits(b));
      }
    }
    return encoded.toString();
  }

  private static boolean isUnreserved(final char c) {
    return c >= 'A' && c <= 'Z'
        || c >= 'a' && c <= 'z'
        || c >= '0' && c <= '9'
        || c == '-'
        || c == '.'
        || c == '_'
        || c == '~';
  }

  /** Trusts exactly the certificates in the PEM bundle, instead of the JVM's CAs. */
  private static SSLContext trustingOnly(final String caBundlePath) {
    try (final var in = Files.newInputStream(Path.of(caBundlePath))) {
      final var certificates = CertificateFactory.getInstance("X.509").generateCertificates(in);
      if (certificates.isEmpty()) {
        throw new IllegalArgumentException("ca-bundle-path holds no PEM certificate");
      }
      final var trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
      trustStore.load(null, null);
      int index = 0;
      for (final var certificate : certificates) {
        trustStore.setCertificateEntry("ca-" + index++, certificate);
      }
      final var trustManagers =
          TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
      trustManagers.init(trustStore);
      final var context = SSLContext.getInstance("TLS");
      context.init(null, trustManagers.getTrustManagers(), null);
      return context;
    } catch (final IOException | GeneralSecurityException e) {
      throw new IllegalArgumentException("ca-bundle-path cannot be read as PEM certificates", e);
    }
  }

  private static final class NoEnvironment extends EnvironmentLoader {

    @Serial private static final long serialVersionUID = 1L;

    @Override
    public @Nullable String loadVariable(final String name) {
      return null;
    }
  }
}
