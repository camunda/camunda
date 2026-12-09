/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.secretstore.azure;

import static io.camunda.secretstore.azure.StubAzureHttpClient.environment;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.util.Context;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.camunda.secretstore.CachingSecretStore;
import io.camunda.secretstore.ConcurrentSecretStore;
import io.camunda.secretstore.InMemorySecretCache;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.file.Path;
import java.time.Duration;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.publisher.Mono;

/**
 * Throttles the store over real HTTPS, with a mocked Key Vault ({@link MockAzure}) answering {@code
 * 429} and {@code Retry-After} as Key Vault does: the SDK's own HTTP client, retry policy and
 * header handling run as in production. The Key Vault emulator never throttles, so only a mock can
 * show that a throttled resolution is retried while the wait fits in the call timeout, and is
 * reported as the whole store being unavailable rather than as a failed secret once it does not:
 * only that lets the engine retry it with backoff instead of raising an incident at once.
 *
 * <p>Every test uses the default retries and timeouts. Each signs in with a user-assigned managed
 * identity of its own, as MSAL caches managed identity tokens process-wide per client ID.
 */
final class AzureKeyVaultThrottlingIT {

  private static final Logger LOG = LoggerFactory.getLogger(AzureKeyVaultThrottlingIT.class);

  private static final List<String> MANAGED_IDENTITY_SOURCES =
      List.of("IDENTITY_ENDPOINT", "IDENTITY_HEADER", "MSI_ENDPOINT", "IMDS_ENDPOINT");
  private static final Duration CALL_TIMEOUT = AzureKeyVaultStoreConfig.DEFAULT_CALL_TIMEOUT;

  /**
   * {@code camunda.secrets.max-concurrency}'s default, restated from {@code
   * io.camunda.configuration.Secrets}, which this module does not depend on.
   */
  private static final int DEFAULT_MAX_CONCURRENCY =
      Math.max(8, 2 * Runtime.getRuntime().availableProcessors());

  /**
   * {@code camunda.processing.engine.secrets.batch-resolution-limit}'s default: the most names one
   * partition's background resolution asks the store for at once.
   */
  private static final int DEFAULT_BATCH_RESOLUTION_LIMIT = 20;

  @TempDir private static Path certificateDirectory;
  private static MockAzure azure;

  private final String tenantId = UUID.randomUUID().toString();
  private final String clientId = UUID.randomUUID().toString();
  private final String token = "token-" + UUID.randomUUID();
  private final String vaultHost = "v" + shortId() + RoutedHttpClient.VAULT_DOMAIN;
  private final String secretName = "api-key-" + shortId();

  @BeforeAll
  static void startMockAzure() throws Exception {
    assumeTrue(
        MANAGED_IDENTITY_SOURCES.stream().allMatch(variable -> System.getenv(variable) == null),
        () ->
            "MSAL would get managed identity tokens from this host, not the mock: one of "
                + MANAGED_IDENTITY_SOURCES
                + " is set");
    azure = MockAzure.start(certificateDirectory);
  }

  @AfterAll
  static void stopMockAzure() {
    if (azure != null) {
      azure.close();
    }
  }

  @AfterEach
  void resetMockAzure() {
    azure.reset();
  }

  @Test
  void shouldResolveOnceKeyVaultStopsThrottlingWithinTheCallTimeout() {
    // given — two waits of 1s, which together fit in the retry budget of half the call timeout
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultThrottlesThenHolds(vaultHost, tenantId, token, secretName, "s3cr3t", "1", 2);

    try (final var store = store(azure.httpClient())) {
      // when
      final var resolution = timed(() -> store.resolve(Set.of(secretName)));

      // then
      assertThat(resolution.result()).containsEntry(secretName, new Resolved("s3cr3t"));
      assertThat(resolution.elapsed()).isLessThan(CALL_TIMEOUT);
    }

    // then — retried after the wait Key Vault asked for each time, not after the shorter backoff
    final var reads = azure.signedInReadsOf(vaultHost, secretName);
    assertThat(reads).hasSize(3);
    assertThat(gapsBetween(reads)).allSatisfy(gap -> assertThat(gap).isGreaterThanOrEqualTo(1000));
  }

  @Test
  void shouldReportTheStoreUnavailableWhileKeyVaultKeepsThrottling() {
    // given
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultKeepsThrottling(vaultHost, tenantId, token, "1");

    try (final var store = store(azure.httpClient())) {
      // when / then — the whole store, not this one secret, so the engine retries it with backoff
      // rather than raising an incident on the first throttled answer
      final var elapsed =
          timed(
                  () ->
                      assertThatThrownBy(() -> store.resolve(Set.of(secretName)))
                          .isInstanceOf(SecretStoreUnavailableException.class)
                          .hasMessage(
                              "Azure Key Vault is unavailable to read secret "
                                  + secretName
                                  + ": Key Vault answered HTTP 429 Throttled: Request was not"
                                  + " processed because too many requests were received. Reason:"
                                  + " VaultRequestTypeLimitReached"))
              .elapsed();
      assertThat(elapsed).isLessThan(CALL_TIMEOUT);
    }

    // then — retried while the waits fit in half of the 5s call timeout: twice 1s, not a third time
    final var reads = azure.signedInReadsOf(vaultHost, secretName);
    assertThat(reads).hasSize(3);
    assertThat(gapsBetween(reads)).allSatisfy(gap -> assertThat(gap).isGreaterThanOrEqualTo(1000));
  }

  @Test
  void shouldRetryAsOftenAsConfiguredWhenAThrottledAnswerAsksForNoWait() {
    // given — a 429 without Retry-After, so the backoff alone spaces the retries
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultKeepsThrottling(vaultHost, tenantId, token, null);

    try (final var store = store(azure.httpClient())) {
      // when / then
      final var elapsed =
          timed(
                  () ->
                      assertThatThrownBy(() -> store.resolve(Set.of(secretName)))
                          .isInstanceOf(SecretStoreUnavailableException.class)
                          .hasMessageContaining("Key Vault answered HTTP 429 Throttled"))
              .elapsed();
      assertThat(elapsed).isLessThan(CALL_TIMEOUT);
    }

    // then — every retry made, as the backoff of all of them fits in the budget by construction
    assertThat(azure.signedInReadsOf(vaultHost, secretName))
        .hasSize(AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES + 1);
  }

  @Test
  void shouldGiveUpAsUnavailableWhenRetryAfterOutlastsTheRetryBudget() {
    // within the 5s call timeout, but past the retry budget of half of it
    assertGivesUpAtOnceWhenThrottledWith("3");
  }

  @Test
  void shouldGiveUpAsUnavailableWhenRetryAfterOutlastsTheCallTimeout() {
    assertGivesUpAtOnceWhenThrottledWith("10");
  }

  @Test
  void shouldGiveUpAsUnavailableWhenRetryAfterIsADateBeyondTheCallTimeout() {
    assertGivesUpAtOnceWhenThrottledWith(
        DateTimeFormatter.RFC_1123_DATE_TIME.format(
            ZonedDateTime.now(ZoneOffset.UTC).plusSeconds(10)));
  }

  private void assertGivesUpAtOnceWhenThrottledWith(final String retryAfter) {
    // given
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultKeepsThrottling(vaultHost, tenantId, token, retryAfter);

    try (final var store = store(azure.httpClient())) {
      // when / then — reported with Key Vault's answer at once, rather than as a call timeout
      final var elapsed =
          timed(
                  () ->
                      assertThatThrownBy(() -> store.resolve(Set.of(secretName)))
                          .isInstanceOf(SecretStoreUnavailableException.class)
                          .hasMessageContaining("Key Vault answered HTTP 429 Throttled"))
              .elapsed();
      assertThat(elapsed).isLessThan(CALL_TIMEOUT);
    }

    // then
    assertThat(azure.signedInReadsOf(vaultHost, secretName)).hasSize(1);
  }

  @Test
  void shouldFailAFannedOutResolutionAsUnavailableWhileKeyVaultKeepsThrottling() {
    // given — one partition's batch of distinct references, fanned out one name per call as in
    // production
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultKeepsThrottling(vaultHost, tenantId, token, "1");
    final var names = names("ref", DEFAULT_BATCH_RESOLUTION_LIMIT);
    final var pool = Executors.newVirtualThreadPerTaskExecutor();

    try (final var store =
        new ConcurrentSecretStore(
            store(azure.httpClient()), pool, new Semaphore(DEFAULT_MAX_CONCURRENCY, true))) {
      // when / then — the whole call fails as unavailable, never with a failed secret
      assertThatThrownBy(() -> store.resolve(names))
          .isInstanceOf(SecretStoreUnavailableException.class)
          .hasMessageContaining("Key Vault answered HTTP 429 Throttled");
    } finally {
      pool.shutdownNow();
    }

    // then — no read went past the retries its own budget allows
    assertThat(names)
        .allSatisfy(
            name -> assertThat(azure.signedInReadsOf(vaultHost, name)).hasSizeLessThanOrEqualTo(3));
  }

  @Test
  void shouldNotReadKeyVaultMoreConcurrentlyThanTheConcurrencyLimitOnAColdCache() throws Exception {
    // given — partitions resolving full batches at once, more names together than the default
    // limit, as after a restart; a batch alone cannot reach it on a host with more than 10 cores
    azure.imdsIssues(clientId, token, 3600);
    azure.vaultHoldsEverySecretAfter(vaultHost, tenantId, token, Duration.ofMillis(500));
    final int partitions = DEFAULT_MAX_CONCURRENCY / DEFAULT_BATCH_RESOLUTION_LIMIT + 2;
    final var batches =
        IntStream.range(0, partitions)
            .mapToObj(partition -> names("p" + partition, DEFAULT_BATCH_RESOLUTION_LIMIT))
            .toList();
    final var http = new InFlightVaultRequests(azure.httpClient());
    final var pool = Executors.newVirtualThreadPerTaskExecutor();
    final var callers = Executors.newFixedThreadPool(partitions);

    try (final var store =
        new CachingSecretStore(
            new ConcurrentSecretStore(
                store(http), pool, new Semaphore(DEFAULT_MAX_CONCURRENCY, true)),
            new InMemorySecretCache())) {
      http.resetPeak();

      // when
      final List<Callable<Map<String, SecretResolutionResult>>> resolutions =
          batches.stream()
              .<Callable<Map<String, SecretResolutionResult>>>map(
                  batch -> () -> store.resolve(batch))
              .toList();
      final var results = new HashMap<String, SecretResolutionResult>();
      for (final Future<Map<String, SecretResolutionResult>> resolution :
          callers.invokeAll(resolutions)) {
        results.putAll(resolution.get());
      }

      // then — every name resolved from the vault, read once
      final var allNames = batches.stream().flatMap(Set::stream).toList();
      assertThat(results)
          .hasSize(allNames.size())
          .allSatisfy(
              (name, result) -> assertThat(result).isEqualTo(new Resolved("value-of-" + name)));
      assertThat(allNames)
          .allSatisfy(name -> assertThat(azure.signedInReadsOf(vaultHost, name)).hasSize(1));
    } finally {
      callers.shutdownNow();
      pool.shutdownNow();
    }

    // then — the limit is reached, never exceeded
    LOG.info(
        "Peak concurrent Key Vault requests of one node on a cold cache: {} (max-concurrency {},"
            + " {} partitions resolving {} names each)",
        http.peak(),
        DEFAULT_MAX_CONCURRENCY,
        partitions,
        DEFAULT_BATCH_RESOLUTION_LIMIT);
    assertThat(http.peak()).isEqualTo(DEFAULT_MAX_CONCURRENCY);
  }

  private AzureKeyVaultSecretStore store(final HttpClient httpClient) {
    return AzureKeyVaultSecretStore.fromConfig(
        "pt-" + shortId(),
        "default",
        new AzureKeyVaultStoreConfig(
            "https://" + vaultHost,
            null,
            null,
            clientId,
            null,
            AzureKeyVaultStoreConfig.DEFAULT_MAX_RETRIES,
            CALL_TIMEOUT,
            AzureKeyVaultStoreConfig.DEFAULT_ATTEMPT_TIMEOUT),
        new SimpleMeterRegistry(),
        environment(Map.of()),
        httpClient);
  }

  private static Set<String> names(final String prefix, final int count) {
    return IntStream.range(0, count)
        .mapToObj(i -> prefix + "-" + i + "-" + shortId())
        .collect(Collectors.toSet());
  }

  /** The milliseconds between each read the vault received and the next one. */
  private static List<Long> gapsBetween(final List<LoggedRequest> reads) {
    return IntStream.range(1, reads.size())
        .mapToObj(
            i ->
                reads.get(i).getLoggedDate().getTime() - reads.get(i - 1).getLoggedDate().getTime())
        .toList();
  }

  private static <T> Timed<T> timed(final Supplier<T> call) {
    final long start = System.nanoTime();
    final var result = call.get();
    return new Timed<>(result, Duration.ofNanos(System.nanoTime() - start));
  }

  private static String shortId() {
    return UUID.randomUUID().toString().substring(0, 8);
  }

  private record Timed<T>(T result, Duration elapsed) {}

  /**
   * Counts the requests to a vault that are in flight at once, from being sent until their answer
   * arrives, and keeps the highest count seen.
   */
  private static final class InFlightVaultRequests implements HttpClient {

    private final HttpClient delegate;
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();

    private InFlightVaultRequests(final HttpClient delegate) {
      this.delegate = delegate;
    }

    @Override
    public Mono<HttpResponse> send(final HttpRequest request) {
      return send(request, Context.NONE);
    }

    @Override
    public Mono<HttpResponse> send(final HttpRequest request, final Context context) {
      if (!isToVault(request)) {
        return delegate.send(request, context);
      }
      return Mono.defer(
          () -> {
            started();
            return delegate.send(request, context).doFinally(signal -> inFlight.decrementAndGet());
          });
    }

    @Override
    public HttpResponse sendSync(final HttpRequest request, final Context context) {
      if (!isToVault(request)) {
        return delegate.sendSync(request, context);
      }
      started();
      try {
        return delegate.sendSync(request, context);
      } finally {
        inFlight.decrementAndGet();
      }
    }

    int peak() {
      return peak.get();
    }

    /** Forgets the requests of the store's startup check. */
    void resetPeak() {
      peak.set(inFlight.get());
    }

    private void started() {
      peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
    }

    private static boolean isToVault(final HttpRequest request) {
      return request.getUrl().getHost().endsWith(RoutedHttpClient.VAULT_DOMAIN);
    }
  }
}
