/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.tuple;

import com.azure.core.credential.AccessToken;
import com.azure.security.keyvault.secrets.SecretClientBuilder;
import io.camunda.secretstore.SecretListEntry;
import io.camunda.secretstore.SecretStatus;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import reactor.core.publisher.Mono;

/** Listing in container mode, over the stubbed Key Vault API ({@link StubAzureHttpClient}). */
class AzureKeyVaultContainerListingTest {

  private static final String VAULT_URL = "https://my-vault.vault.azure.net";
  private static final Instant NOW = Instant.parse("2026-06-01T12:00:00Z");
  private static final String STORE =
      "Azure Key Vault store 'default' of physical tenant 'pt1' at '" + VAULT_URL + "'";
  private static final String CONTAINER = "camunda-container";

  @Test
  void shouldListTheContainerSecretsTopLevelFieldNamesWithOneRead() {
    // given
    final var http =
        signedIn()
            .putSecret(
                CONTAINER,
                "{\"user\": \"user-value\", \"password\": \"password-value\", \"API_KEY\": 1,"
                    + " \"nested\": {\"inner\": \"inner-value\"}}");
    try (final var log = LogCapturer.capturing(ContainerSecretResolver.class, Level.TRACE);
        final var store = store(config(Duration.ofSeconds(30)), http)) {
      final var readsAtStartup = secretPathsRead(http).size();

      // when
      final var names = store.list();

      // then — whatever their values, and without logging any of them
      assertThat(names).containsExactly("user", "password", "API_KEY", "nested");
      final var reads = secretPathsRead(http);
      assertThat(reads.subList(readsAtStartup, reads.size()))
          .containsExactly("/secrets/" + CONTAINER + "/");
      assertThat(log.messages()).isNotEmpty().noneMatch(message -> message.contains("-value"));
    }
  }

  @Test
  void shouldReportUnavailableNamingTheContainerWhenItIsMissing() {
    // given — as the AWS and GCP stores do, so a mistyped container-secret-id is not an empty list
    final var http = signedIn().putSecret("another-secret", "value");
    try (final var store = store(config(Duration.ofSeconds(30)), http)) {

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageStartingWith(
              STORE + " is unavailable to list the fields of container secret " + CONTAINER + ": ")
          .hasMessageContaining("404")
          .hasMessageNotContaining("'get' secret permission");
    }
  }

  @Test
  void shouldListNoNamesWhenTheContainerSecretIsDisabled() {
    // given — Key Vault refuses to return a disabled secret's value, so its fields are unknown
    final var http = signedIn().putDisabledSecret(CONTAINER);
    try (final var log = LogCapturer.capturing(ContainerSecretResolver.class, Level.INFO);
        final var store = store(config(Duration.ofSeconds(30)), http)) {

      // when
      final var first = store.list();
      final var second = store.listEntries();

      // then — logged once, as listing bypasses the cache and would repeat on every request
      assertThat(first).isEmpty();
      assertThat(second).isEmpty();
      assertThat(log.messages())
          .filteredOn(message -> message.contains(" lists no secrets"))
          .containsExactly(
              STORE
                  + " lists no secrets: its container secret '"
                  + CONTAINER
                  + "' is disabled. Further listings with no secrets are not logged again");
    }
  }

  @Test
  void shouldListNoNamesWhenTheContainerSecretIsEmpty() {
    // given — as an empty container secret resolves no name either
    final var http = signedIn().putSecret(CONTAINER, "");
    try (final var log = LogCapturer.capturing(ContainerSecretResolver.class, Level.INFO);
        final var store = store(config(Duration.ofSeconds(30)), http)) {

      // when
      final var names = store.list();

      // then
      assertThat(names).isEmpty();
      assertThat(log.messages())
          .contains(
              STORE
                  + " lists no secrets: its container secret '"
                  + CONTAINER
                  + "' is empty. Further listings with no secrets are not logged again");
    }
  }

  @Test
  void shouldListAnExpiredAndNotYetActiveContainerKeepingItsStateForEveryField() {
    // given — unlike a disabled one, Key Vault still returns this container secret's value
    final var http =
        signedIn().putSecret(CONTAINER, "{\"a\": \"x\", \"b\": \"y\"}", NOW.plusSeconds(1), NOW);
    final var resolver = resolver(http);

    // when
    final var listed = resolver.listSecrets();

    // then — what each field's status is derived from later, without reading the container again
    assertThat(listed)
        .extracting(
            ListedSecret::name,
            ListedSecret::enabled,
            ListedSecret::expiresOn,
            ListedSecret::notBefore)
        .containsExactly(
            tuple("a", true, utc(NOW), utc(NOW.plusSeconds(1))),
            tuple("b", true, utc(NOW), utc(NOW.plusSeconds(1))));
  }

  @Test
  void shouldListEveryFieldWithTheStateOfTheContainerSecret() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{\"a\": \"x\", \"b\": \"y\"}", null, NOW);
    try (final var store = store(config(Duration.ofSeconds(30)), http)) {

      // when
      final var entries = store.listEntries();

      // then
      assertThat(entries)
          .containsExactly(
              new SecretListEntry("a", SecretStatus.EXPIRED),
              new SecretListEntry("b", SecretStatus.EXPIRED));
    }
  }

  @Test
  void shouldReportUnavailableNamingTheContainerWhenItIsNotAJsonObject() {
    for (final var value : List.of("{\"a\": \"top-secret", "[\"top-secret\"]")) {
      // given
      final var http = signedIn().putSecret(CONTAINER, value);
      try (final var log = LogCapturer.capturing(ContainerSecretResolver.class, Level.TRACE);
          final var store = store(config(Duration.ofSeconds(30)), http)) {

        // when
        final var failure = catchThrowable(store::list);

        // then
        assertThat(failure)
            .as(value)
            .isInstanceOf(SecretStoreUnavailableException.class)
            .hasMessageStartingWith(
                STORE + " cannot list its secrets: Container secret '" + CONTAINER + "' is not ")
            .hasMessageNotContaining("top-secret")
            .hasNoCause();
        assertThat(log.messages()).as(value).noneMatch(message -> message.contains("top-secret"));
      }
    }
  }

  @Test
  void shouldReportUnavailableAndNameTheGetPermissionWhenReadingIsDenied() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{}");
    try (final var store = store(config(Duration.ofSeconds(30)), http)) {
      http.answerVaultWith(403);

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage(
              STORE
                  + " is unavailable to list the fields of container secret "
                  + CONTAINER
                  + ": Key Vault answered HTTP 403 Forbidden: Key Vault answered 403. To list"
                  + " them, grant the identity the 'Key Vault Secrets User' role on the vault, or,"
                  + " if the vault uses access policies, the 'get' secret permission");
    }
  }

  @Test
  void shouldNotBlameThePermissionWhenTheVaultsNetworkRulesRefuseTheCaller() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{}");
    try (final var store = store(config(Duration.ofSeconds(30)), http)) {
      http.answerVaultWith(403, "ForbiddenByFirewall");

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage(
              STORE
                  + " is unavailable to list the fields of container secret "
                  + CONTAINER
                  + ": Key Vault answered HTTP 403 Forbidden: Client address is not authorized");
    }
  }

  @Test
  void shouldReportAnyOtherReadFailureAsUnavailableWithKeyVaultsAnswer() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{}");
    try (final var store = store(config(0, Duration.ofSeconds(30)), http)) {
      http.answerVaultWith(500);

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage(
              STORE
                  + " is unavailable to list the fields of container secret "
                  + CONTAINER
                  + ": Key Vault answered HTTP 500 Error: Key Vault answered 500");
    }
  }

  @Test
  void shouldReportUnavailableRatherThanListNoNamesWhenTheVaultRejectsTheToken() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{\"a\": \"x\"}");
    try (final var store = store(config(0, Duration.ofSeconds(30)), http)) {
      http.answerVaultWith(401);

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageStartingWith(
              STORE + " is unavailable to list the fields of container secret " + CONTAINER + ": ")
          .hasMessageContaining("401")
          .hasMessageNotContaining("'get' secret permission");
    }
  }

  @Test
  @Timeout(30)
  void shouldFailListingAsUnavailableWithinTheCallTimeout() {
    // given
    final var http = signedIn().putSecret(CONTAINER, "{\"a\": \"x\"}");
    try (final var store = store(config(0, Duration.ofSeconds(1)), http)) {
      http.hangSecretReads();

      // when / then
      assertThatThrownBy(store::list)
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessage(
              STORE
                  + " is unavailable: it did not read container secret "
                  + CONTAINER
                  + " within the call timeout of PT1S");
    }
  }

  private static List<String> secretPathsRead(final StubAzureHttpClient http) {
    return http.requests().stream()
        .filter(StubAzureHttpClient.Request::isAuthorizedVaultRequest)
        .filter(request -> request.secretName() != null)
        .map(request -> request.original().getUrl().getPath())
        .toList();
  }

  private static OffsetDateTime utc(final Instant instant) {
    return OffsetDateTime.ofInstant(instant, ZoneOffset.UTC);
  }

  private static StubAzureHttpClient signedIn() {
    return StubAzureHttpClient.signingIn(3600);
  }

  private static AzureKeyVaultSecretStore store(
      final AzureKeyVaultStoreConfig config, final StubAzureHttpClient http) {
    return AzureKeyVaultSecretStore.fromConfig(
        "pt1",
        "default",
        config,
        new SimpleMeterRegistry(),
        StubAzureHttpClient.environment(Map.of()),
        http,
        InstantSource.fixed(NOW));
  }

  /** A resolver reading the stub directly, to see what it keeps of the container secret. */
  private static ContainerSecretResolver resolver(final StubAzureHttpClient http) {
    final var client =
        new SecretClientBuilder()
            .vaultUrl(VAULT_URL)
            .credential(
                request ->
                    Mono.just(new AccessToken(StubAzureHttpClient.TOKEN, OffsetDateTime.MAX)))
            .httpClient(http)
            .buildClient();
    return new ContainerSecretResolver(
        client,
        CONTAINER,
        InstantSource.fixed(NOW),
        "test store",
        new CallTimeout(ForkJoinPool.commonPool(), AzureKeyVaultStoreConfig.DEFAULT_CALL_TIMEOUT));
  }

  private static AzureKeyVaultStoreConfig config(final Duration callTimeout) {
    return config(AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES, callTimeout);
  }

  /** The attempt timeout is the default, shortened to the call timeout when that is shorter. */
  private static AzureKeyVaultStoreConfig config(final int maxRetries, final Duration callTimeout) {
    final var defaultAttempt = AzureKeyVaultStoreConfig.DEFAULT_ATTEMPT_TIMEOUT;
    return new AzureKeyVaultStoreConfig(
        VAULT_URL,
        "camunda-",
        "container",
        null,
        null,
        maxRetries,
        callTimeout,
        callTimeout.compareTo(defaultAttempt) < 0 ? callTimeout : defaultAttempt);
  }
}
