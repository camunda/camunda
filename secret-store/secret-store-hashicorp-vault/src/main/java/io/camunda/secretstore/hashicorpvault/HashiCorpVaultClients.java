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
import io.camunda.secretstore.hashicorpvault.HashiCorpVaultStoreConfig.AuthMethod;
import io.github.jopenlibs.vault.EnvironmentLoader;
import io.github.jopenlibs.vault.Vault;
import io.github.jopenlibs.vault.VaultConfig;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.response.AuthResponse;
import io.github.jopenlibs.vault.rest.RestException;
import java.io.IOException;
import java.io.Serial;
import java.net.ConnectException;
import java.net.http.HttpClient;
import java.net.http.HttpClient.Version;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.time.Duration;
import java.util.Collections;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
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
 *   <li>{@code callTimeout} limits connecting and the wait for each answer's headers, in whole
 *       seconds rounded up, as the driver treats 0 as no timeout. It does not limit reading the
 *       body: {@link #bounded} limits the caller's wait for a whole call.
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

  /** What a 503 means for a call, as Vault answers it also while it is sealed or not yet active. */
  static final String SEALED_OR_NOT_READY =
      "Vault is sealed or not ready, or a proxy in front of it has no healthy backend";

  private static final HexFormat HEX = HexFormat.of().withUpperCase();

  private final HashiCorpVaultStoreConfig config;
  private final HttpClient httpClient;
  private final String address;
  private final int readTimeoutSeconds;
  private final ExecutorService callExecutor;
  private final CallTimeout callTimeout;

  /**
   * @throws IllegalArgumentException if {@code caBundlePath} is set but cannot be read or holds no
   *     certificate
   */
  HashiCorpVaultClients(final HashiCorpVaultStoreConfig config) {
    this(config, StoreIdentity.DEFAULT);
  }

  /**
   * @param identity the store and physical tenant, named in the call threads' names
   * @throws IllegalArgumentException if {@code caBundlePath} is set but cannot be read or holds no
   *     certificate
   */
  HashiCorpVaultClients(final HashiCorpVaultStoreConfig config, final StoreIdentity identity) {
    this.config = config;
    callExecutor =
        Executors.newCachedThreadPool(
            Thread.ofPlatform()
                .daemon()
                .name("secret-store-hashicorp-vault-call-" + identity.threadSuffix() + "-", 0)
                .factory());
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
   * Runs one call to Vault, waiting for it at most the store's call timeout, see {@link
   * CallTimeout}.
   *
   * @param what what the call does, for the failure message, e.g. {@code "sign in"}
   * @throws VaultException what the call throws, as it is: the driver's message for an HTTP error
   *     embeds Vault's response body, so a caller must not log or wrap it (see {@code signIn})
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
   * Signs in with AppRole on the configured auth mount.
   *
   * <p>A sign-in that times out here may still complete in Vault: the token it issues is never used
   * and lives until its TTL, and a {@code secret_id} with limited uses loses one. Every later
   * attempt is then refused once they run out, until the operator supplies a new one.
   *
   * @throws SignInRefusedException if Vault answers 400, 401 or 403
   * @throws SecretStoreUnavailableException if signing in fails otherwise; the message holds the
   *     HTTP status or kind of I/O failure only, as the driver's message can embed Vault's answer
   */
  SignedIn loginWithAppRole(final String roleId, final String secretId) {
    return signIn(
        "sign in with AppRole",
        () ->
            create(null)
                .auth()
                .loginByAppRole(encodeSegments(config.authMount()), roleId, secretId));
  }

  /** Signs in with a Kubernetes service account token; fails as {@link #loginWithAppRole}. */
  SignedIn loginWithKubernetes(final String role, final String jwt) {
    return signIn(
        "sign in with Kubernetes",
        () ->
            create(null)
                .auth()
                // unlike AppRole, the driver takes the whole auth path here, not the mount
                .loginByKubernetes(role, jwt, "auth/" + encodeSegments(config.authMount())));
  }

  private SignedIn signIn(final String what, final VaultCall<AuthResponse> login) {
    final AuthResponse response;
    try {
      response = bounded(what, login);
    } catch (final VaultException e) {
      // no cause: the driver's message for an HTTP error embeds the response body
      final var message = message(what, describe(Context.SIGN_IN, e));
      final var status = e.getHttpStatusCode();
      if (status == 400 || status == 401 || status == 403) {
        throw new SignInRefusedException(message);
      }
      throw new SecretStoreUnavailableException(message);
    }
    final var token = response.getAuthClientToken();
    if (token == null || token.isBlank()) {
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: the answer to " + what + " holds no token");
    }
    return new SignedIn(create(token), response.getAuthLeaseDuration(), response.isAuthRenewable());
  }

  /**
   * Asks Vault to extend the token of {@code vault}. The answer holds the same token, so the client
   * stays as it is.
   *
   * @return the token's new TTL in seconds, above 0
   * @throws SecretStoreUnavailableException if renewing fails, also when Vault refuses the token or
   *     its answer holds no TTL (the driver reads a missing, malformed or zero one as 0, which
   *     would look like a token that never expires); the message holds the HTTP status or kind of
   *     I/O failure only, as the driver's message can embed Vault's answer
   */
  long renew(final Vault vault) {
    final long lease;
    try {
      lease = bounded("renew the token", () -> vault.auth().renewSelf()).getAuthLeaseDuration();
    } catch (final VaultException e) {
      // no cause: the driver's message for an HTTP error embeds the response body
      throw new SecretStoreUnavailableException(
          message("renew the token", describe(Context.RENEW, e)));
    }
    if (lease <= 0) {
      // a token that never expires is only possible at sign-in: a renewal of one is not asked for
      throw new SecretStoreUnavailableException(
          "HashiCorp Vault is unavailable: the answer to renewing the token holds no TTL");
    }
    return lease;
  }

  /**
   * Asks Vault, with the token of {@code vault}, for the token's own data. The answer is not kept:
   * it holds the token.
   *
   * @throws VaultException if Vault answers anything but 200 with a token id: the driver reads a
   *     body it cannot parse as an empty one, which must not count as a token Vault accepts. The
   *     message is the driver's for an HTTP error and embeds Vault's answer, so a caller must not
   *     log or wrap it.
   * @throws SecretStoreUnavailableException past the call timeout, if the caller is interrupted, or
   *     if the clients are closed
   */
  void lookupSelf(final Vault vault) throws VaultException {
    final var id = bounded("check the token", () -> vault.auth().lookupSelf()).getId();
    if (id == null || id.isBlank()) {
      throw new VaultException("the answer holds no token id", 200);
    }
  }

  /**
   * Asks Vault to revoke the token of {@code vault}, which ends it before its TTL.
   *
   * @throws VaultException if Vault answers anything but 204. The message is the driver's for an
   *     HTTP error and embeds Vault's answer, so a caller must not log or wrap it.
   * @throws SecretStoreUnavailableException past the call timeout, if the caller is interrupted, or
   *     if the clients are closed
   */
  void revokeSelf(final Vault vault) throws VaultException {
    bounded(
        "revoke the token",
        () -> {
          vault.auth().revokeSelf();
          return Boolean.TRUE;
        });
  }

  /**
   * The exception for a call that failed for {@code reason}, which must hold no part of Vault's
   * answer: only a status or the kind of I/O failure, as {@link #describe} gives.
   */
  static SecretStoreUnavailableException unavailable(final String what, final String reason) {
    return new SecretStoreUnavailableException(message(what, reason));
  }

  private static String message(final String what, final String reason) {
    return "HashiCorp Vault is unavailable: cannot " + what + ": " + reason;
  }

  /**
   * What a failed read reports: the HTTP status, or the kind of I/O failure. The other calls use
   * {@link #describe(Context, VaultException)}, which says more.
   */
  static String describe(final VaultException e) {
    final var status = e.getHttpStatusCode();
    if (status != 0) {
      return "HTTP " + status;
    }
    return "no usable answer (" + failureOf(e).getClass().getSimpleName() + ")";
  }

  /**
   * Why a call other than a read failed, in words an operator can act on. Only a status and the
   * simple name of an exception are used, never the driver's message, which embeds Vault's answer.
   */
  String describe(final Context context, final VaultException e) {
    final var status = e.getHttpStatusCode();
    if (status != 0) {
      final var hint = hint(context, status);
      return hint == null ? "HTTP " + status : "HTTP " + status + ": " + hint;
    }
    final var chain = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
    for (var t = (Throwable) e; t != null && chain.add(t); t = t.getCause()) {
      if (t instanceof SSLException) {
        return "TLS handshake failed ("
            + t.getClass().getSimpleName()
            + "): check that address matches the server certificate and that its issuer is"
            + " trusted (ca-bundle-path, or the JVM trust store when it is not set)";
      }
    }
    final var failure = failureOf(e);
    final var name = failure.getClass().getSimpleName();
    if (failure instanceof HttpTimeoutException) {
      return "no answer within the call timeout (" + name + ")";
    }
    if (failure instanceof ConnectException) {
      return "unreachable (" + name + ")";
    }
    return "no usable answer (" + name + ")";
  }

  private @Nullable String hint(final Context context, final int status) {
    return switch (context) {
      case SIGN_IN ->
          switch (status) {
            case 400, 401, 403 -> "Vault rejected the credential";
            case 503 -> SEALED_OR_NOT_READY;
            default -> null;
          };
      case RENEW ->
          switch (status) {
            case 403 ->
                "Vault no longer accepts the token (expired or revoked), or its policy lacks update on"
                    + " auth/token/renew-self";
            case 503 -> SEALED_OR_NOT_READY;
            default -> null;
          };
      case REVOKE ->
          switch (status) {
            case 403 ->
                "Vault no longer accepts the token (already revoked or ended), or its policy lacks"
                    + " update on auth/token/revoke-self";
            case 503 -> SEALED_OR_NOT_READY;
            default -> null;
          };
      case LOOKUP ->
          switch (status) {
            case 403 ->
                config.authMethod() == AuthMethod.TOKEN
                    ? "Vault rejected the token (expired, revoked, or its policy lacks"
                        + " auth/token/lookup-self); the token method sends it as it is"
                    : "the token is not accepted (revoked, ended, or its policy lacks"
                        + " auth/token/lookup-self); reads may still work";
            case 200 -> "the answer holds no token id";
            case 503 -> SEALED_OR_NOT_READY;
            default -> null;
          };
    };
  }

  /**
   * The first throwable under the driver's own wrappers: the driver wraps every I/O failure twice,
   * in a {@link RestException} inside the {@link VaultException}, neither of which says what went
   * wrong.
   */
  private static Throwable failureOf(final VaultException e) {
    final var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
    var failure = (Throwable) e;
    while ((failure instanceof VaultException || failure instanceof RestException)
        && failure.getCause() != null
        && seen.add(failure)) {
      failure = failure.getCause();
    }
    return failure;
  }

  /** The call a failure belongs to, which decides what its status means. */
  enum Context {
    SIGN_IN,
    RENEW,
    REVOKE,
    LOOKUP
  }

  /**
   * The driver path of an entry: the mount, then the path inside it, with every segment
   * percent-encoded so that it reaches Vault as written.
   *
   * <p>Empty, {@code .} and {@code ..} segments are not refused: Vault resolves {@code ..}, and the
   * driver drops empty segments for KV version 2, so a caller must refuse such paths: one-by-one
   * mode refuses names that are not one plain segment, and container mode uses a path that the
   * settings rules have checked.
   *
   * @param pathInMount the path of the entry inside the mount, segments separated by {@code /}
   */
  String fullPath(final String pathInMount) {
    return encodeSegments(config.mount()) + "/" + encodeSegments(pathInMount);
  }

  /**
   * Stops the shared {@link HttpClient}, aborting calls in flight ({@link HttpClient#close()} would
   * wait for a stalled body), and interrupts the threads that run them. A caller waiting in {@link
   * #bounded} then sees its call fail.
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
      final var c = (char) (b & 0xFF);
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

  /**
   * A client holding a token, and what Vault said about its life.
   *
   * @param lease the token's TTL in seconds as Vault answered, 0 for a token that never expires
   * @param renewable whether Vault will extend the token
   */
  record SignedIn(Vault vault, long lease, boolean renewable) {}

  private static final class NoEnvironment extends EnvironmentLoader {

    @Serial private static final long serialVersionUID = 1L;

    @Override
    public @Nullable String loadVariable(final String name) {
      return null;
    }
  }
}
