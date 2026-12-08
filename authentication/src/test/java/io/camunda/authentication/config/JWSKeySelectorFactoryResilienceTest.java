/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.authentication.config;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.awaitility.Awaitility.await;

import com.github.tomakehurst.wiremock.http.Fault;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.KeySourceException;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSelector;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.KeyUse;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jose.jwk.source.JWKSetRetrievalException;
import com.nimbusds.jose.jwk.source.JWKSetUnavailableException;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.JWSKeySelector;
import com.nimbusds.jose.proc.SecurityContext;
import com.nimbusds.jose.util.JSONObjectUtils;
import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.core.config.Configurator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

/**
 * Behaviour of the JWKS source a {@link JWSKeySelectorFactory} builds when the identity provider is
 * slow or down. Every test uses its own endpoint path, because the WireMock server is shared.
 */
@ExtendWith(OutputCaptureExtension.class)
final class JWSKeySelectorFactoryResilienceTest {

  @RegisterExtension
  static WireMockExtension wireMock =
      WireMockExtension.newInstance().configureStaticDsl(true).build();

  private static final Duration AWAIT = Duration.ofSeconds(10);

  private static final List<JWSKeySelectorFactory> FACTORIES = new CopyOnWriteArrayList<>();

  private static RSAKey key;
  private static RSAKey otherKey;

  /** Stops the background refreshes, which would otherwise hit another test's stubs. */
  @AfterEach
  void closeFactories() {
    FACTORIES.forEach(JWSKeySelectorFactory::close);
    FACTORIES.clear();
  }

  @BeforeAll
  static void generateKeys() throws JOSEException {
    key = newKey("kid-1");
    otherKey = newKey("kid-2");
  }

  @Test
  void shouldRefreshTheCachedJwkSetInTheBackgroundWithoutAnyFurtherRequests() throws Exception {
    // given a warm cache that is about to expire
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = shortLivedFactory().createJWSKeySelector(url(path));
    warmUp(selector, key);
    final var fetchesWhenWarm = requestCount(path);

    // when no request arrives

    // then the source fetches again on its own
    await()
        .atMost(AWAIT)
        .untilAsserted(() -> assertThat(requestCount(path)).isGreaterThan(fetchesWhenWarm));
  }

  @Test
  void shouldStopTheBackgroundRefreshOnceTheFactoryIsClosed() {
    // given a warm cache whose first background refresh is due 3s after the load: 10s time-to-live
    // minus the 6.6s refresh-ahead time minus the 0.4s refresh timeout. The load completes on the
    // request path, so no fetch is in flight when warmUp returns.
    final var path = uniquePath();
    stubJwks(path, key);
    final var factory = timingFactory(10_000, 400, 6_600, 400);
    warmUp(factory.createJWSKeySelector(url(path)), key);
    final var fetchesWhenWarm = requestCount(path);

    // when the factory is closed, as Spring does when the context shuts down
    factory.close();

    // then the refresh that was due does not happen, although the wait outlasts it
    await()
        .during(Duration.ofSeconds(4))
        .atMost(Duration.ofSeconds(6))
        .untilAsserted(() -> assertThat(requestCount(path)).isEqualTo(fetchesWhenWarm));
  }

  @Test
  void shouldBuildNoSourceWhenAnAdditionalUriIsInvalid() {
    // given a factory that counts the sources it builds
    final var built = new AtomicInteger();
    final var factory =
        factoryWithSources(
            url -> {
              built.incrementAndGet();
              return failingSource();
            });

    // when the selector is requested twice, as on two bearer requests, with an invalid additional
    // URI that a later request would meet again
    final var attempts =
        IntStream.range(0, 2)
            .mapToObj(
                i ->
                    catchThrowable(
                        () ->
                            factory.createJWSKeySelector(
                                "http://localhost/" + uniquePath(), List.of("http://[invalid"))))
            .toList();

    // then each attempt fails, and no source was built or kept
    assertThat(attempts)
        .allSatisfy(e -> assertThat(e).isInstanceOf(IllegalArgumentException.class));
    assertThat(built).hasValue(0);
  }

  @Test
  void shouldScheduleTheBackgroundRefreshForEverySourceOfACompositeSelector() throws Exception {
    // given
    final var primary = uniquePath();
    final var additional = uniquePath();
    stubJwks(primary, key);
    stubJwks(additional, otherKey);
    final var selector =
        shortLivedFactory().createJWSKeySelector(url(primary), List.of(url(additional)));

    // when the composite has queried both sources once
    warmUp(selector, otherKey);
    final var primaryWhenWarm = requestCount(primary);
    final var additionalWhenWarm = requestCount(additional);

    // then each source refreshes in the background
    await()
        .atMost(AWAIT)
        .untilAsserted(
            () -> {
              assertThat(requestCount(primary)).isGreaterThan(primaryWhenWarm);
              assertThat(requestCount(additional)).isGreaterThan(additionalWhenWarm);
            });
  }

  @Test
  void shouldKeepServingFromTheWarmCacheWhileTheBackgroundRefreshIsStuck(
      final CapturedOutput output) throws Exception {
    // given a warm cache whose background refresh starts after about a second
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector =
        timingFactory(30_000, 4_000, 25_000, 3_000).createJWSKeySelector(url(path));
    select(selector, key);

    // when the endpoint then stops answering and the refresh starts
    wireMock.stubFor(
        get(urlEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(3_500)));
    await().atMost(AWAIT).untilAsserted(() -> assertThat(requestCount(path)).isGreaterThan(1));
    final var fetchesWhileStuck = requestCount(path);

    // then a request is answered from the cache before the stuck refresh gives up
    assertThat(select(selector, key)).isNotEmpty();
    assertThat(requestCount(path)).isEqualTo(fetchesWhileStuck);
    assertThat(backgroundWarningsFor(output, path)).isEmpty();
    await()
        .atMost(AWAIT)
        .untilAsserted(() -> assertThat(backgroundWarningsFor(output, path)).hasSize(1));
  }

  @Test
  void shouldApplyTheConfiguredHttpReadTimeoutToTheJwksFetch() {
    // given an endpoint slower than the configured read timeout, but faster than the 3s default
    final var path = uniquePath();
    wireMock.stubFor(
        get(urlEqualTo(path)).willReturn(aResponse().withStatus(200).withFixedDelay(1_500)));
    final var selector = timingFactory(60_000, 5_000, 1_000, 300).createJWSKeySelector(url(path));

    // when
    final var failure = catchKeySelection(selector);

    // then the fetch gave up at the configured 300ms; with the default it would have succeeded
    assertThat(failure)
        .isInstanceOf(JWKSetUnavailableException.class)
        .hasRootCauseInstanceOf(SocketTimeoutException.class);
  }

  @Test
  void shouldForceAFreshFetchWhenTheKidIsUnknownEvenWithinTheTtl() throws Exception {
    // given a warm cache without kid-2
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = track(new JWSKeySelectorFactory()).createJWSKeySelector(url(path));
    select(selector, key);

    // when the provider rotates to a key the cache does not know
    stubJwks(path, otherKey);

    // then the unknown kid is looked up with a fresh fetch, not served from the stale cache
    assertThat(select(selector, otherKey)).isNotEmpty();
    assertThat(requestCount(path)).isEqualTo(2);
  }

  @Test
  void shouldRunTheSharedRefreshSchedulerOnADaemonThread() throws Exception {
    // given a source whose first fetch succeeded, which is when Nimbus schedules the refresh and
    // the scheduler starts its thread
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = track(new JWSKeySelectorFactory()).createJWSKeySelector(url(path));

    // when
    select(selector, key);

    // then a host JVM can still exit
    await()
        .atMost(AWAIT)
        .untilAsserted(
            () ->
                assertThat(
                        Thread.getAllStackTraces().keySet().stream()
                            .filter(
                                t ->
                                    t.getName()
                                        .equals(
                                            JWSKeySelectorFactory.REFRESH_SCHEDULER_THREAD_NAME))
                            .toList())
                    .hasSize(1)
                    .allMatch(Thread::isDaemon));
  }

  @Test
  void shouldRunTheBackgroundFetchesOnDaemonThreads() throws Exception {
    // when
    final var fetchThread =
        JWSKeySelectorFactory.REFRESH_FETCH_EXECUTOR.submit(Thread::currentThread).get();

    // then
    assertThat(fetchThread.isDaemon()).isTrue();
    assertThat(fetchThread.isVirtual()).isTrue();
    assertThat(fetchThread.getName())
        .startsWith(JWSKeySelectorFactory.REFRESH_FETCH_THREAD_NAME_PREFIX);
  }

  @Test
  void shouldKeepServingConcurrentRequestsFromTheWarmCacheWhileTheEndpointIsDown()
      throws Exception {
    // given a warm cache whose background refresh starts after about a second
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector =
        timingFactory(30_000, 1_000, 28_000, 3_000).createJWSKeySelector(url(path));
    select(selector, key);

    // when the endpoint then fails, and the background refresh has run into it
    wireMock.stubFor(get(urlEqualTo(path)).willReturn(aResponse().withStatus(500)));
    await().atMost(AWAIT).untilAsserted(() -> assertThat(requestCount(path)).isGreaterThan(1));

    // then concurrent requests are all served from the cache until it expires
    final var requests =
        IntStream.range(0, 8)
            .mapToObj(
                i ->
                    CompletableFuture.supplyAsync(
                        () -> {
                          try {
                            return select(selector, key);
                          } catch (final Exception e) {
                            throw new IllegalStateException(e);
                          }
                        }))
            .toList();
    assertThat(requests)
        .allSatisfy(
            request ->
                assertThat(request)
                    .succeedsWithin(AWAIT)
                    .satisfies(keys -> assertThat(keys).isNotEmpty()));
  }

  @Test
  void shouldVerifyConcurrentlyWhileTheFirstJwksFetchIsStillInFlight() throws Exception {
    // given a cold cache and an endpoint that holds its answer for 2s, below the 3s read timeout,
    // so every caller hits the cache miss while the first fetch is still in flight
    final var path = uniquePath();
    wireMock.stubFor(
        get(urlEqualTo(path))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(jwksBody(key))
                    .withFixedDelay(2_000)));
    final var selector = track(new JWSKeySelectorFactory()).createJWSKeySelector(url(path));
    final var threadCount = 20;
    final var executor = Executors.newFixedThreadPool(threadCount);
    try {
      // when 20 threads ask for the key at the same time
      final var start = new CountDownLatch(1);
      final List<Future<Integer>> futures =
          IntStream.range(0, threadCount)
              .mapToObj(
                  i ->
                      executor.submit(
                          () -> {
                            start.await();
                            return select(selector, key).size();
                          }))
              .toList();
      start.countDown();

      // and the endpoint has the first fetch, while every caller still waits on it
      await().atMost(AWAIT).until(() -> requestCount(path) >= 1);
      assertThat(futures).noneMatch(Future::isDone);

      // then every thread gets the key, and the endpoint is hit once, or at most twice when a
      // thread loses the lock race just as the first result lands; never once per thread
      for (final var future : futures) {
        assertThat(future.get(10, TimeUnit.SECONDS)).isEqualTo(1);
      }
      assertThat(requestCount(path)).isLessThanOrEqualTo(2);
    } finally {
      executor.shutdownNow();
    }
  }

  @Test
  void shouldFailInsteadOfServingStaleKeysOnceTheCacheHasExpiredAndTheIdpIsDown() throws Exception {
    // given a warm cache with a short staleness bound
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = shortLivedFactory().createJWSKeySelector(url(path));
    warmUp(selector, key);

    // when the identity provider goes down
    wireMock.stubFor(
        get(urlEqualTo(path)).willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)));

    // then once the cache has expired, a request forces a fresh fetch that fails, instead of
    // being served the stale keys
    await()
        .atMost(AWAIT)
        .untilAsserted(
            () ->
                assertThatThrownBy(() -> select(selector, key))
                    .isInstanceOf(JWKSetUnavailableException.class));
  }

  @Test
  void shouldRejectTimingsWhoseRefreshMarginReachesTheTtl() {
    // when a margin of exactly the TTL is given, which Nimbus accepts and then never schedules
    // then
    assertThatThrownBy(() -> timingFactory(5_000, 1_000, 4_000, 1_000))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("must be less than the cache time-to-live");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "http://u:s3cret@idp.test/a b",
        "https://user:s3cret/w@idp.test/jwks",
        "https://user:s3cret#w@idp.test",
        "https://us@er:s3cret@idp.test/certs",
        "https:/user:s3cret@idp.test/certs",
        "https:user:s3cret@idp.test/certs"
      })
  void shouldNotQuoteAMalformedJwkSetUriInTheError(final String jwkSetUri) {
    // when // then
    assertThatThrownBy(() -> track(new JWSKeySelectorFactory()).createJWSKeySelector(jwkSetUri))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageNotContaining("s3cret")
        .hasMessageNotContaining("idp.test")
        .hasNoCause();
  }

  @Test
  void shouldAcceptAJwkSetUriWithoutAnAuthority() {
    // when // then
    assertThatCode(
            () -> track(new JWSKeySelectorFactory()).createJWSKeySelector("file:///tmp/jwks.json"))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldWarnOnceWithTheRedactedJwkSetUriWhenARequestCannotFetchTheKeys(
      final CapturedOutput output) {
    // given an endpoint that answers 500, addressed with credentials and a query
    final var path = uniquePath();
    wireMock.stubFor(get(urlEqualTo(path + "?t=s3cret")).willReturn(aResponse().withStatus(500)));
    final var uri = "http://u:s3cret@localhost:" + wireMock.getPort() + path + "?t=s3cret";
    final var selector = track(new JWSKeySelectorFactory()).createJWSKeySelector(uri);

    // when two requests fail
    catchKeySelection(selector);
    catchKeySelection(selector);

    // then one WARN names the endpoint without the secrets, and carries no stack trace
    final var warnings = warningsFor(output, path);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.getFirst())
        .contains("http://…@localhost:" + wireMock.getPort() + path + "…")
        .contains("JWKSetRetrievalException")
        .doesNotContain("s3cret");
    assertThat(output.getAll()).doesNotContain("s3cret").doesNotContain("\tat ");
  }

  @ParameterizedTest
  @CsvSource(
      delimiter = '|',
      value = {
        "403 | JWKSetRetrievalException <- IOException: HTTP 403)",
        "500 | JWKSetRetrievalException <- IOException: HTTP 500)",
        "404 | JWKSetRetrievalException <- FileNotFoundException)"
      })
  void shouldNameTheHttpErrorWithoutTheUrlOrTheReasonPhrase(
      final int status, final String expected, final CapturedOutput output) {
    // given an endpoint addressed with credentials that answers an error with its own reason phrase
    final var path = uniquePath();
    wireMock.stubFor(
        get(urlEqualTo(path))
            .willReturn(aResponse().withStatus(status).withStatusMessage("s3cret")));
    final var uri = "http://u:s3cret@localhost:" + wireMock.getPort() + path;
    final var selector = track(new JWSKeySelectorFactory()).createJWSKeySelector(uri);

    // when
    catchKeySelection(selector);

    // then the WARN tells the errors apart, without the URL or the server's text
    assertThat(warningsFor(output, path)).singleElement().asString().contains(expected);
    assertThat(output.getAll()).doesNotContain("s3cret");
  }

  @Test
  void shouldWarnAboutTheFailedSourceWhenAnAdditionalSourceStillSuppliesTheKey(
      final CapturedOutput output) throws Exception {
    // given a primary JWKS endpoint that fails and an additional one that serves the key
    final var primary = uniquePath();
    final var additional = uniquePath();
    wireMock.stubFor(get(urlEqualTo(primary)).willReturn(aResponse().withStatus(500)));
    stubJwks(additional, key);
    final var selector =
        track(new JWSKeySelectorFactory())
            .createJWSKeySelector(url(primary), List.of(url(additional)));

    // when
    final var keys = select(selector, key);

    // then the token is still verifiable, and one WARN names the failed primary only
    assertThat(keys).isNotEmpty();
    assertThat(warningsFor(output, primary)).hasSize(1);
    assertThat(warningsFor(output, additional)).isEmpty();
  }

  @Test
  void shouldWarnAboutAnUnparsablePrimaryWhenAnAdditionalSourceStillSuppliesTheKey(
      final CapturedOutput output) throws Exception {
    // given a primary JWKS endpoint that answers with no JWK Set and an additional one that serves
    // the key
    final var primary = uniquePath();
    final var additional = uniquePath();
    wireMock.stubFor(
        get(urlEqualTo(primary))
            .willReturn(
                aResponse()
                    .withHeader("Content-Type", "application/json")
                    .withBody("not a JWK Set")));
    stubJwks(additional, key);
    final var selector =
        track(new JWSKeySelectorFactory())
            .createJWSKeySelector(url(primary), List.of(url(additional)));

    // when
    final var keys = select(selector, key);

    // then the token is still verifiable, and one WARN names the unparsable primary only
    assertThat(keys).isNotEmpty();
    final var unparsable =
        output
            .getAll()
            .lines()
            .filter(line -> line.contains("returned an unparsable JWK Set"))
            .toList();
    assertThat(unparsable).singleElement().asString().contains(" WARN ", primary);
    assertThat(warningsFor(output, primary)).isEmpty();
    assertThat(output.getAll().lines().filter(line -> line.contains(" WARN ")))
        .noneMatch(line -> line.contains(additional));
  }

  @Test
  void shouldWarnAboutAFailedEndpointWhenASubclassOverridesCreateJWKSource(
      final CapturedOutput output) {
    // given a subclass that builds its own source, which fails, for a URI with secrets
    final var path = uniquePath();
    final var uri = "http://user:s3cret@127.0.0.1:1" + path + "?sig=s3cret";
    final var selector = factoryWithSources(url -> failingSource()).createJWSKeySelector(uri);

    // when
    final var thrown = catchKeySelection(selector);

    // then the factory still reports the failure, naming the redacted endpoint
    assertThat(thrown).isInstanceOf(JWKSetUnavailableException.class);
    final var warnings = warningsFor(output, path);
    assertThat(warnings).hasSize(1);
    assertThat(warnings.getFirst()).contains("http://…@127.0.0.1:1" + path + "…");
    assertThat(output.getAll()).doesNotContain("s3cret");
  }

  @Test
  void shouldWarnAboutTheFailedPrimaryWhenASubclassOverridesCreateJWKSourceForSeveralEndpoints(
      final CapturedOutput output) throws Exception {
    // given a subclass whose primary source fails and whose additional source holds the key
    final var primary = uniquePath();
    final var additional = uniquePath();
    final var factory =
        factoryWithSources(
            url ->
                url.getPath().equals(primary)
                    ? failingSource()
                    : (selector, context) -> selector.select(new JWKSet(key)));
    final var selector =
        factory.createJWSKeySelector(
            "http://127.0.0.1:1" + primary, List.of("http://127.0.0.1:1" + additional));

    // when
    final var keys = select(selector, key);

    // then the key is returned, and one WARN names the failed primary only
    assertThat(keys).isNotEmpty();
    assertThat(warningsFor(output, primary)).hasSize(1);
    assertThat(warningsFor(output, additional)).isEmpty();
  }

  @Test
  void shouldNameTheRedactedEndpointWhenTheCompositeLogsAFailedSourceOfASubclass(
      final CapturedOutput output) throws Exception {
    // given a subclass whose failing primary source prints its raw URI, secrets included
    final var primary = uniquePath();
    final var primaryUri = "http://user:s3cret@127.0.0.1:1" + primary + "?sig=s3cret";
    final var factory =
        factoryWithSources(
            url ->
                url.getPath().equals(primary)
                    ? new JWKSource<>() {
                      @Override
                      public List<JWK> get(final JWKSelector selector, final SecurityContext c)
                          throws KeySourceException {
                        return failingSource().get(selector, c);
                      }

                      @Override
                      public String toString() {
                        return url.toString();
                      }
                    }
                    : (selector, context) -> selector.select(new JWKSet(key)));
    final var selector =
        factory.createJWSKeySelector(primaryUri, List.of("http://127.0.0.1:1" + uniquePath()));
    final var compositeLogger = CompositeJWKSource.class.getName();
    Configurator.setLevel(compositeLogger, Level.DEBUG);

    // when
    try {
      select(selector, key);
    } finally {
      Configurator.setLevel(compositeLogger, (Level) null);
    }

    // then the composite names the failed source by its redacted endpoint
    assertThat(output.getAll().lines().filter(line -> line.contains("JWK source [")))
        .singleElement()
        .asString()
        .contains(" DEBUG ", "[http://…@127.0.0.1:1" + primary + "…]");
    assertThat(output.getAll()).doesNotContain("s3cret");
  }

  @Test
  void shouldWarnWithTheRedactedJwkSetUriWhenABackgroundRefreshFails(final CapturedOutput output)
      throws Exception {
    // given a warm cache that refreshes in the background
    final var path = uniquePath();
    stubJwks(path, key);
    final var uri = "http://u:s3cret@localhost:" + wireMock.getPort() + path;
    final var selector = shortLivedFactory().createJWSKeySelector(uri);
    warmUp(selector, key);

    // when the endpoint starts failing
    wireMock.stubFor(get(urlEqualTo(path)).willReturn(aResponse().withStatus(500)));

    // then the failed refresh is logged with the endpoint, without credentials
    await()
        .atMost(AWAIT)
        .untilAsserted(
            () ->
                assertThat(output.getAll())
                    .contains(
                        "Background refresh of the JWK Set at 'http://…@localhost:"
                            + wireMock.getPort()
                            + path
                            + "'"));
    assertThat(output.getAll()).doesNotContain("s3cret").doesNotContain("\tat ");
  }

  @Test
  void shouldWarnForEachSourceWhoseBackgroundRefreshFailsEvenIfTheyDifferOnlyInTheirQuery(
      final CapturedOutput output) throws Exception {
    // given two warm caches for URIs that redact to the same endpoint
    final var path = uniquePath();
    final var first = path + "?realm=a";
    final var second = path + "?realm=b";
    stubJwks(first, key);
    stubJwks(second, key);
    final var factory = shortLivedFactory();
    warmUp(factory.createJWSKeySelector(url(first)), key);
    warmUp(factory.createJWSKeySelector(url(second)), key);

    // when both endpoints start failing
    wireMock.stubFor(get(urlEqualTo(first)).willReturn(aResponse().withStatus(500)));
    wireMock.stubFor(get(urlEqualTo(second)).willReturn(aResponse().withStatus(500)));

    // then each source reports its failed background refresh
    await()
        .atMost(AWAIT)
        .untilAsserted(() -> assertThat(backgroundWarningsFor(output, path)).hasSize(2));
  }

  @Test
  void shouldWarnOnceWhenRepeatedBackgroundRefreshesFail(final CapturedOutput output)
      throws Exception {
    // given a warm cache with a long refresh-ahead window, and an endpoint that starts failing
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = timingFactory(4_000, 400, 3_000, 400).createJWSKeySelector(url(path));
    warmUp(selector, key);
    wireMock.stubFor(get(urlEqualTo(path)).willReturn(aResponse().withStatus(500)));
    await().atMost(AWAIT).until(() -> !backgroundWarningsFor(output, path).isEmpty());

    // when requests inside the refresh-ahead window retry the refresh three more times
    for (int i = 0; i < 3; i++) {
      final var fetches = requestCount(path);
      await()
          .atMost(AWAIT)
          .until(
              () -> {
                select(selector, key);
                return requestCount(path) > fetches;
              });
    }

    // then the endpoint is still warned about only once
    await()
        .during(Duration.ofMillis(500))
        .atMost(AWAIT)
        .untilAsserted(() -> assertThat(backgroundWarningsFor(output, path)).hasSize(1));
  }

  @Test
  void shouldStillWarnWhenRequestsStartFailingAfterABackgroundRefreshWarning(
      final CapturedOutput output) throws Exception {
    // given a warm cache whose background refresh has already warned about the failing endpoint
    final var path = uniquePath();
    stubJwks(path, key);
    final var selector = shortLivedFactory().createJWSKeySelector(url(path));
    warmUp(selector, key);
    wireMock.stubFor(get(urlEqualTo(path)).willReturn(aResponse().withStatus(500)));
    await().atMost(AWAIT).until(() -> !backgroundWarningsFor(output, path).isEmpty());

    // when the cache expires and a request fails
    await().atMost(AWAIT).until(() -> catchKeySelection(selector) != null);

    // then the failing request is warned about too, within the same minute
    assertThat(warningsFor(output, path)).hasSize(1);
  }

  private static List<String> backgroundWarningsFor(
      final CapturedOutput output, final String path) {
    return output
        .getAll()
        .lines()
        .filter(line -> line.contains("Background refresh of the JWK Set") && line.contains(path))
        .toList();
  }

  /** The WARN lines about this test's own endpoint, so output from elsewhere cannot count. */
  private static List<String> warningsFor(final CapturedOutput output, final String path) {
    return output
        .getAll()
        .lines()
        .filter(line -> line.contains("could not be retrieved") && line.contains(path))
        .toList();
  }

  private static JWSKeySelectorFactory shortLivedFactory() {
    return timingFactory(1_500, 400, 600, 400);
  }

  /**
   * A factory with the given time-to-live, refresh timeout, refresh-ahead time and read timeout.
   */
  private static JWSKeySelectorFactory timingFactory(
      final long timeToLive, final long refreshTimeout, final long refreshAhead, final int read) {
    return track(
        new JWSKeySelectorFactory(
            new JWSKeySelectorFactory.Timings(
                JWSKeySelectorFactory.Timings.DEFAULT.connectTimeout(),
                read,
                timeToLive,
                refreshTimeout,
                refreshAhead)));
  }

  /**
   * Loads the keys for the first time. The short timeouts of {@link #shortLivedFactory()} are meant
   * for the behaviour under test, not for the cold first request to WireMock, which can exceed them
   * on a loaded runner, so this retries until a fetch succeeds.
   */
  private static void warmUp(final JWSKeySelector<SecurityContext> selector, final RSAKey signer) {
    await().atMost(AWAIT).ignoreExceptions().until(() -> !select(selector, signer).isEmpty());
  }

  private static List<?> select(final JWSKeySelector<SecurityContext> selector, final RSAKey signer)
      throws Exception {
    final var header = new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(signer.getKeyID()).build();
    return selector.selectJWSKeys(header, null);
  }

  private static Throwable catchKeySelection(final JWSKeySelector<SecurityContext> selector) {
    return catchThrowable(() -> select(selector, key));
  }

  private static RSAKey newKey(final String kid) throws JOSEException {
    return new RSAKeyGenerator(2048)
        .keyID(kid)
        .keyUse(KeyUse.SIGNATURE)
        .algorithm(JWSAlgorithm.RS256)
        .generate();
  }

  private static String jwksBody(final RSAKey signer) {
    return JSONObjectUtils.toJSONString(new JWKSet(signer.toPublicJWK()).toJSONObject());
  }

  private static void stubJwks(final String path, final RSAKey signer) {
    final var body = jwksBody(signer);
    wireMock.stubFor(
        get(urlEqualTo(path))
            .willReturn(
                aResponse()
                    .withStatus(200)
                    .withHeader("Content-Type", "application/json")
                    .withBody(body)));
  }

  private static int requestCount(final String path) {
    return wireMock.findAll(getRequestedFor(urlEqualTo(path))).size();
  }

  /** A factory as a subclass extends it: its own source for each URI, built by an override. */
  private static JWSKeySelectorFactory factoryWithSources(
      final Function<URL, JWKSource<SecurityContext>> sources) {
    return track(
        new JWSKeySelectorFactory() {
          @Override
          protected JWKSource<SecurityContext> createJWKSource(final URL jwkSetUri) {
            return sources.apply(jwkSetUri);
          }
        });
  }

  private static JWKSource<SecurityContext> failingSource() {
    return (jwkSelector, context) -> {
      throw new JWKSetRetrievalException(
          "Couldn't retrieve JWK set", new ConnectException("Connection refused"));
    };
  }

  private static JWSKeySelectorFactory track(final JWSKeySelectorFactory factory) {
    FACTORIES.add(factory);
    return factory;
  }

  private static String uniquePath() {
    return "/" + UUID.randomUUID() + "/jwks.json";
  }

  private static String url(final String path) {
    return "http://localhost:" + wireMock.getPort() + path;
  }
}
