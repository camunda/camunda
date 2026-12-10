/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static io.camunda.secretstore.azure.AzureTestSupport.shortId;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.azure.core.credential.AccessToken;
import com.azure.core.util.Configuration;
import com.azure.security.keyvault.secrets.SecretClient;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import com.azure.security.keyvault.secrets.models.KeyVaultSecret;
import com.azure.security.keyvault.secrets.models.SecretProperties;
import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretListEntry;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStatus;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import reactor.core.publisher.Mono;

/**
 * Drives the store, built through its production {@code fromConfig} path, against {@link
 * LowkeyVaultContainer Lowkey Vault}: the SDK's own client, wire format, HTTPS, Key Vault sign-in
 * challenge, paging and managed identity sign-in all run as in production. Error mapping for every
 * Key Vault answer is covered against stubs by {@link AzureKeyVaultErrorsTest} and the other unit
 * tests; this suite proves the wire path against a real server.
 *
 * <p>Every test uses its own path prefix, so it sees only its own secrets in the one shared vault,
 * and its own user-assigned managed identity client ID, as MSAL caches managed identity tokens
 * process-wide per client ID (see {@link AzureMockedEntraSignInIT}).
 *
 * <p>Lowkey Vault differs from Key Vault in ways that limit what this suite can prove. Each is
 * listed with where, if anywhere, it is covered instead:
 *
 * <ul>
 *   <li>A disabled secret's value is refused with 404, not 403 with inner error code {@code
 *       SecretDisabled}. In one-by-one mode both resolve as {@code NOT_FOUND}, so the outcome is
 *       asserted here. In container mode the two differ: Key Vault's answer lists no fields, while
 *       Lowkey's reads as a missing container secret and fails the listing, so that case is left to
 *       {@link AzureKeyVaultContainerListingTest}.
 *   <li>A name Key Vault cannot hold is answered with 500 for an invalid character, or 404 when too
 *       long, not 400. The store refuses such a name before calling the vault, which is what is
 *       asserted here, so these answers are never reached.
 *   <li>Sign-in is not verified: any bearer token is accepted, and the managed identity endpoint
 *       issues a token for any client ID. So a token for the wrong identity or vault is not caught
 *       here; {@link AzureMockedEntraSignInIT} asserts what the store asks for.
 *   <li>A disabled secret's 404 also means its refusal cannot be told from a missing secret here:
 *       both read as not found.
 *   <li>HTTPS uses a self-signed test certificate, trusted by the test's HTTP client only, and its
 *       sign-in challenge names {@code https://vault.azure.net} because the container is configured
 *       to; Key Vault does so by default.
 *   <li>Lowkey neither throttles nor enforces access policies or network rules, so 403 and 429 and
 *       their retries are covered by stubs only, e.g. {@link
 *       AzureKeyVaultSecretStoreTest#shouldReportAccessDeniedWithKeyVaultsAnswerAndWarnOnlyOnce()},
 *       {@link AzureKeyVaultSecretStoreTest#shouldRetryAThrottledAnswerWhoseRetryAfterFits()} and
 *       {@link
 *       AzureKeyVaultErrorsTest#shouldReportTheStoreUnavailableWhenTheVaultsNetworkRulesRefuseTheCaller()}.
 *   <li>Lowkey's managed identity endpoint issues tokens of its own, so whether a token is logged
 *       is asserted by {@link AzureMockedEntraSignInIT}, which knows the tokens; this suite asserts
 *       it for secret values.
 * </ul>
 *
 * <p>Expired and not yet active secrets are served by Lowkey with their value, as Key Vault does,
 * so the store's own refusal of them is exercised here as in production.
 */
@Testcontainers
final class AzureKeyVaultSecretStoreIT {

  /** Key Vault's default page size, which Lowkey shares. */
  private static final int PAGE_SIZE = 25;

  /**
   * Above the defaults: the first call of a store signs in through Lowkey's managed identity
   * endpoint and opens a TLS connection to a container, which can take longer on a busy CI runner
   * than the defaults allow for a production vault.
   */
  private static final Duration CALL_TIMEOUT = Duration.ofSeconds(30);

  @Container private static final LowkeyVaultContainer LOWKEY = new LowkeyVaultContainer();

  // neither holds resources of its own: both share reactor-netty's global connection pool
  private static LowkeyHttpClient httpClient;
  private static SecretClient admin;

  private final String prefix = "t" + shortId() + "-";

  @BeforeAll
  static void connect() {
    AzureTestSupport.assumeNoManagedIdentitySource("Lowkey Vault");
    httpClient = new LowkeyHttpClient(LOWKEY);
    admin =
        new SecretClientBuilder()
            .vaultUrl(vaultUrl())
            // Lowkey accepts any bearer token
            .credential(
                request -> Mono.just(new AccessToken("admin", OffsetDateTime.now().plusHours(1))))
            .httpClient(httpClient)
            .buildClient();
  }

  @Test
  void shouldResolveSecretsUnderThePathPrefix() {
    // given
    final var dbPassword = secretValue();
    final var apiToken = secretValue();
    seed("db-password", dbPassword);
    seed("api-token", apiToken);

    try (final var logs = CapturedLogs.sdkAndStore();
        final var store = oneByOneStore(prefix)) {
      // when
      final var results = store.resolve(Set.of("db-password", "api-token", "missing"));

      // then
      assertThat(results)
          .containsEntry("db-password", new Resolved(dbPassword))
          .containsEntry("api-token", new Resolved(apiToken));
      assertFailed(results.get("missing"), SecretErrorCode.NOT_FOUND, "not found");
      logs.assertNoneContain(List.of(dbPassword, apiToken));
    }
  }

  @Test
  void shouldNotResolveASecretOfAnotherPathPrefix() {
    // given — two stores on one vault, as two physical tenants with their own prefix
    final var otherPrefix = "t" + shortId() + "-";
    admin.setSecret(otherPrefix + "db-password", "other-tenant");
    admin.setSecret(otherPrefix + "only-other", "other-tenant");
    seed("db-password", "this-tenant");

    try (final var store = oneByOneStore(prefix);
        final var other = oneByOneStore(otherPrefix)) {
      // when
      final var results = store.resolve(Set.of("db-password", "only-other"));
      final var otherResults = other.resolve(Set.of("db-password"));
      final var listed = store.list();
      final var otherListed = other.list();

      // then — each store sees only the secrets under its own prefix
      assertThat(results).containsEntry("db-password", new Resolved("this-tenant"));
      assertFailed(results.get("only-other"), SecretErrorCode.NOT_FOUND, "not found");
      assertThat(otherResults).containsEntry("db-password", new Resolved("other-tenant"));
      assertThat(listed).containsExactly("db-password");
      assertThat(otherListed).containsExactlyInAnyOrder("db-password", "only-other");
    }
  }

  @Test
  void shouldNotResolveADisabledExpiredOrNotYetActiveSecret() {
    // given
    seedWithProperties("disabled", "v", properties -> properties.setEnabled(false));
    seedWithProperties(
        "expired", "v", properties -> properties.setExpiresOn(OffsetDateTime.now().minusDays(1)));
    seedWithProperties(
        "not-yet-active",
        "v",
        properties -> properties.setNotBefore(OffsetDateTime.now().plusDays(1)));

    try (final var store = oneByOneStore(prefix)) {
      // when
      final var results = store.resolve(Set.of("disabled", "expired", "not-yet-active"));

      // then — the store's own refusals, so a secret that failed to be seeded would not pass
      // Lowkey answers a disabled secret with 404, so its refusal reads as not found here
      assertFailed(results.get("disabled"), SecretErrorCode.NOT_FOUND, "not found");
      assertFailed(results.get("expired"), SecretErrorCode.NOT_FOUND, "expired on");
      assertFailed(results.get("not-yet-active"), SecretErrorCode.NOT_FOUND, "is not active until");
    }
  }

  @Test
  void shouldRefuseANameKeyVaultCannotHoldWithoutAskingTheVault() {
    // given — names Lowkey would answer with 500 or 404, and Key Vault with 400; with the prefix,
    // the longest name Key Vault allows is too long
    final var tooLong = "a".repeat(AzureKeyVaultStoreConfig.MAX_SECRET_NAME_LENGTH);

    try (final var store = oneByOneStore(prefix)) {
      final var vaultRequestsBefore = httpClient.vaultRequests().size();

      // when
      final var results = store.resolve(Set.of("API_KEY", "a.b", tooLong));

      // then
      assertFailed(results.get("API_KEY"), SecretErrorCode.INVALID_REF, "Invalid");
      assertFailed(results.get("a.b"), SecretErrorCode.INVALID_REF, "Invalid");
      assertFailed(results.get(tooLong), SecretErrorCode.INVALID_REF, "Invalid");
      assertThat(httpClient.vaultRequests()).hasSize(vaultRequestsBefore);
    }
  }

  @Test
  void shouldListEverySecretUnderThePathPrefixAcrossPages() {
    // given — more secrets than fit on one page
    final var names = IntStream.range(0, PAGE_SIZE + 2).mapToObj(i -> "secret-" + i).toList();
    names.forEach(name -> seed(name, "v"));

    try (final var store = oneByOneStore(prefix)) {
      final var vaultRequestsBefore = httpClient.vaultRequests().size();

      // when
      final var listed = store.list();

      // then — the store followed Key Vault's paging link at least once
      assertThat(listed).containsExactlyInAnyOrderElementsOf(names);
      assertThat(
              httpClient
                  .vaultRequests()
                  .subList(vaultRequestsBefore, httpClient.vaultRequests().size()))
          .anySatisfy(url -> assertThat(url.getQuery()).contains("$skiptoken="));
    }
  }

  @Test
  void shouldListEachSecretWithItsState() {
    // given
    seed("active", "v");
    seedWithProperties("disabled", "v", properties -> properties.setEnabled(false));
    seedWithProperties(
        "expired", "v", properties -> properties.setExpiresOn(OffsetDateTime.now().minusDays(1)));
    seedWithProperties(
        "not-yet-active",
        "v",
        properties -> properties.setNotBefore(OffsetDateTime.now().plusDays(1)));

    try (final var store = oneByOneStore(prefix)) {
      // when
      final var entries = store.listEntries();

      // then
      assertThat(entries)
          .containsExactlyInAnyOrder(
              new SecretListEntry("active", SecretStatus.ACTIVE),
              new SecretListEntry("disabled", SecretStatus.DISABLED),
              new SecretListEntry("expired", SecretStatus.EXPIRED),
              new SecretListEntry("not-yet-active", SecretStatus.NOT_YET_ACTIVE));
    }
  }

  @Test
  void shouldResolveAndListTheFieldsOfAContainerSecret() {
    // given — reference names Key Vault could not hold as secret names are fine as fields
    final var dbPassword = secretValue();
    final var apiKey = secretValue();
    seed(
        "app-config",
        "{\"DB_PASSWORD\":\"%s\",\"API_KEY\":\"%s\",\"NUM\":42}".formatted(dbPassword, apiKey));

    try (final var logs = CapturedLogs.sdkAndStore();
        final var store = containerStore("app-config")) {
      // when
      final var results = store.resolve(Set.of("DB_PASSWORD", "API_KEY", "NUM", "MISSING"));
      final var entries = store.listEntries();

      // then
      assertThat(results)
          .containsEntry("DB_PASSWORD", new Resolved(dbPassword))
          .containsEntry("API_KEY", new Resolved(apiKey));
      assertFailed(results.get("NUM"), SecretErrorCode.INVALID_REF, "is not a string value");
      assertFailed(results.get("MISSING"), SecretErrorCode.NOT_FOUND, "MISSING");
      assertThat(entries)
          .containsExactlyInAnyOrder(
              new SecretListEntry("DB_PASSWORD", SecretStatus.ACTIVE),
              new SecretListEntry("API_KEY", SecretStatus.ACTIVE),
              new SecretListEntry("NUM", SecretStatus.ACTIVE));
      logs.assertNoneContain(List.of(dbPassword, apiKey));
    }
  }

  @Test
  void shouldListTheFieldsOfAnExpiredContainerSecretAsExpiredAndResolveNone() {
    // given
    seedWithProperties(
        "app-config",
        "{\"DB_PASSWORD\":\"c0nt41ner\"}",
        properties -> properties.setExpiresOn(OffsetDateTime.now().minusDays(1)));

    try (final var store = containerStore("app-config")) {
      // when
      final var results = store.resolve(Set.of("DB_PASSWORD"));
      final var entries = store.listEntries();

      // then
      assertFailed(results.get("DB_PASSWORD"), SecretErrorCode.NOT_FOUND, "expired on");
      assertThat(entries).containsExactly(new SecretListEntry("DB_PASSWORD", SecretStatus.EXPIRED));
    }
  }

  @Test
  void shouldFailToListWhenTheContainerSecretIsMissing() {
    // given
    try (final var store = containerStore("missing")) {
      // when
      final var listing = catchThrowable(store::list);
      final var results = store.resolve(Set.of("DB_PASSWORD"));

      // then
      assertThat(listing)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("HTTP 404");
      assertFailed(results.get("DB_PASSWORD"), SecretErrorCode.NOT_FOUND, "not found");
    }
  }

  @Test
  void shouldFailToListWhenTheContainerSecretIsNotAJsonObject() {
    // given
    seed("app-config", "[\"not\", \"an\", \"object\"]");

    try (final var store = containerStore("app-config")) {
      // when
      final var listing = catchThrowable(store::list);

      // then
      assertThat(listing)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("is not a JSON object");
    }
  }

  @Test
  void shouldStartButFailOnFirstUseWhenTheVaultIsUnreachable() {
    // given — nothing listens on port 1
    final var unreachable = new LowkeyHttpClient(LOWKEY, "https://localhost:1");

    try (final var startupLog = LogCapturer.capturing(StartupCheck.class, Level.WARN);
        // when — the store is still built despite the dead endpoint
        final var store = store(prefix, null, 0, unreachable)) {

      // then — the startup check only warns, and the failure surfaces on the first real call
      assertThat(startupLog.messagesAt(Level.WARN))
          .anySatisfy(message -> assertThat(message).contains("the vault is unreachable"));
      assertThatThrownBy(store::list).isInstanceOf(SecretStoreUnavailableException.class);
    }
  }

  private void seed(final String name, final String value) {
    admin.setSecret(prefix + name, value);
  }

  private void seedWithProperties(
      final String name, final String value, final Consumer<SecretProperties> properties) {
    final var secret = new KeyVaultSecret(prefix + name, value);
    properties.accept(secret.getProperties());
    admin.setSecret(secret);
  }

  private AzureKeyVaultSecretStore oneByOneStore(final String pathPrefix) {
    return store(pathPrefix, null, AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES, httpClient);
  }

  private AzureKeyVaultSecretStore containerStore(final String containerSecretId) {
    return store(
        prefix, containerSecretId, AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES, httpClient);
  }

  private static AzureKeyVaultSecretStore store(
      final String pathPrefix,
      final @Nullable String containerSecretId,
      final int maxRetries,
      final LowkeyHttpClient client) {
    final var config =
        new AzureKeyVaultStoreConfig(
            vaultUrl(),
            pathPrefix,
            containerSecretId,
            UUID.randomUUID().toString(),
            null,
            maxRetries,
            CALL_TIMEOUT,
            // unused: the store applies it only to an HTTP client of its own
            AzureKeyVaultStoreConfig.DEFAULT_ATTEMPT_TIMEOUT);
    return AzureKeyVaultSecretStore.fromConfig(
        "pt-" + shortId(),
        "default",
        config,
        new SimpleMeterRegistry(),
        Configuration.NONE,
        client);
  }

  private static void assertFailed(
      final @Nullable SecretResolutionResult result,
      final SecretErrorCode code,
      final String messagePart) {
    assertThat(result)
        .isInstanceOfSatisfying(
            Failed.class,
            failed -> {
              assertThat(failed.code()).isEqualTo(code);
              assertThat(failed.message()).contains(messagePart);
            });
  }

  private static String vaultUrl() {
    return "https://" + LowkeyVaultContainer.VAULT_HOST;
  }

  private static String secretValue() {
    return "value-" + UUID.randomUUID();
  }
}
