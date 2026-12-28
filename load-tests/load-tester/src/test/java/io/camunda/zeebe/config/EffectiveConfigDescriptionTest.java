/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static io.camunda.zeebe.config.ConfigTestSupport.SECRET;
import static io.camunda.zeebe.config.ConfigTestSupport.entriesOf;
import static io.camunda.zeebe.config.ConfigTestSupport.entriesStartingWith;
import static io.camunda.zeebe.config.ConfigTestSupport.withProfile;
import static io.camunda.zeebe.config.ConfigTestSupport.withVariables;
import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.params.provider.Arguments.argumentSet;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;

class EffectiveConfigDescriptionTest {

  private static final List<String> NOTHING = List.of();

  /**
   * Takes an environment, the entries that the line has for it, and the text that is nowhere in the
   * line. That no secret and no line break is in the line is checked for every environment.
   */
  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource({
    "valuesOfSettings",
    "durations",
    "waysOfConfiguringASetting",
    "lists",
    "textThatIsNotPlain",
    "starterAndWorker",
    "namedClients",
    "settingsThatAreNotPrinted"
  })
  void shouldDescribeTheSettingsOfAnEnvironmentTheWayTheApplicationUsesThem(
      final MockEnvironment environment,
      final List<String> printed,
      final List<String> notPrinted) {
    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).containsAll(printed);
    assertThat(notPrinted).filteredOn(description::contains).isEmpty();
    assertThat(description).doesNotContain(SECRET, "\n", "\r");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "camunda.client.rest-address",
        "camunda.client.restAddress",
        "camunda.client.rest_address"
      })
  void shouldDescribeASettingOnceUnderItsDashedNameWhicheverWayItIsSpelled(final String spelling) {
    // given
    final var environment = new MockEnvironment().withProperty(spelling, "http://gateway:8080");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .filteredOn(entry -> entry.contains("rest-address"))
        .containsExactly("camunda.client.rest-address=http://gateway:8080");
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "camunda.client.auth.client-secret",
        "camunda.client.auth.clientSecret",
        "camunda.client.AUTH.CLIENT_SECRET",
        "camunda.client.auth.password",
        "camunda.client.auth.token-url",
        "camunda.client.auth.keystore-password",
        "camunda.client.mtls.key-passphrase",
        "camunda.client.mtls.key",
        "camunda.client.mtls.cert-path",
        "camunda.client.cloud.cluster-id",
        "camunda.client.cluster-variables.variables[0].name",
        "camunda.client.cluster-variables.variables[0].value",
        "camunda.client.ca-certificate-path",
        "camunda.clients.query.auth.client-secret",
        "camunda.clients.query.auth.password",
        "camunda.clients.query.mtls.key",
        "camunda.clients.query.ca-certificate-path",
        "load-tester.optimize.client-secret",
        "load-tester.optimize.client-id",
        "load-tester.optimize.audience"
      })
  void shouldNeverPrintASettingOfACredentialSectionWhicheverWayItIsSpelled(final String spelling) {
    // given
    final var environment = new MockEnvironment().withProperty(spelling, SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain(SECRET);
  }

  @Test
  void shouldDescribeTheAuthenticationMethodAndNoOtherSettingOfTheSection() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.auth.method", "oidc")
            .withProperty("camunda.client.auth.client-secret", SECRET)
            .withProperty("camunda.client.auth.token-url", "https://idp/token/" + SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesStartingWith(description, "camunda.client.auth."))
        .containsExactly("camunda.client.auth.method=oidc");
    assertThat(description).doesNotContain(SECRET);
  }

  @ParameterizedTest(name = "unprintable name #{index}")
  @ValueSource(strings = {"alpha\nbravo", "charlie delta"})
  void shouldNotLetTheNameOfAWorkerOverrideBreakTheLine(final String name) {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.override[" + name + "].max-jobs-active", "6")
            .withProperty("camunda.client.worker.override.plain-task.max-jobs-active", "7");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("\n", "alpha", "bravo", "charlie delta");
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.worker.override.****.max-jobs-active=6",
            "camunda.client.worker.override.plain-task.max-jobs-active=7");
  }

  @ParameterizedTest(name = "{argumentSetName}")
  @MethodSource("workerOverridesWhoseNamesAreNotPrinted")
  void shouldGiveEveryWorkerOverrideWhoseNameIsNotPrintedItsOwnKey(
      final MockEnvironment environment, final List<String> overrides) {
    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesStartingWith(description, "camunda.client.worker.override."))
        .containsExactlyInAnyOrderElementsOf(overrides);
    assertThat(description).doesNotContain("alpha", "bravo", "charlie", "echo", "foxtrot");
  }

  @Test
  void shouldNotDescribeAnInheritedWorkerOverrideWhoseNameIsNotPrintedAsOverridden() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.override[bravo charlie].max-jobs-active", "6")
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.main.worker.override[alpha bravo].max-jobs-active", "8");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    final var shared = entriesStartingWith(description, "camunda.client.worker.override.");
    final var named = entriesStartingWith(description, "camunda.clients.main.worker.override.");
    assertThat(shared).hasSize(1).allMatch(entry -> entry.endsWith(".max-jobs-active=6"));
    assertThat(named).hasSize(1).allMatch(entry -> entry.endsWith(".max-jobs-active=8"));
    assertThat(named.get(0).substring("camunda.clients.main.".length()))
        .isNotEqualTo(shared.get(0).substring("camunda.client.".length()));
  }

  @ParameterizedTest(name = "{0} model at 100 per {1} -> {2} in flight")
  @CsvSource({"open,1s,1000", "closed,1s,100", "closed,10s,10", "open,10s,100"})
  void shouldDescribeTheMaxInFlightRequestsOfTheWorkloadModelAndTheRatePerSecond(
      final String workloadModel, final String rateDuration, final String maxInFlight) {
    // given
    final var environment =
        withProfile(
            new MockEnvironment()
                .withProperty("load-tester.starter.rate", "100")
                .withProperty("load-tester.starter.rate-duration", rateDuration)
                .withProperty("load-tester.starter.workload-model", workloadModel),
            "starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.max-in-flight-requests=" + maxInFlight,
            "load-tester.starter.rate-duration=" + rateDuration);
  }

  static Stream<Arguments> workerOverridesWhoseNamesAreNotPrinted() {
    return Stream.of(
        argumentSet(
            "in the order of their names, whichever way they are given",
            new MockEnvironment()
                .withProperty("camunda.client.worker.override[charlie delta].max-jobs-active", "8")
                .withProperty("camunda.client.worker.override[alpha\nbravo].max-jobs-active", "6")
                .withProperty("camunda.client.worker.override[echo\tfoxtrot].max-jobs-active", "9")
                .withProperty("camunda.client.worker.override.plain-task.max-jobs-active", "7"),
            List.of(
                "camunda.client.worker.override.****.max-jobs-active=6",
                "camunda.client.worker.override.****2.max-jobs-active=8",
                "camunda.client.worker.override.****3.max-jobs-active=9",
                "camunda.client.worker.override.plain-task.max-jobs-active=7")),
        argumentSet(
            "names with the same hash code",
            new MockEnvironment()
                .withProperty("camunda.client.worker.override[Aa task].max-jobs-active", "6")
                .withProperty("camunda.client.worker.override[BB task].max-jobs-active", "8"),
            List.of(
                "camunda.client.worker.override.****.max-jobs-active=6",
                "camunda.client.worker.override.****2.max-jobs-active=8")));
  }

  static Stream<Arguments> valuesOfSettings() {
    return Stream.of(
        argumentSet(
            "a property of the load tester and of the client",
            new MockEnvironment()
                .withProperty("load-tester.starter.threads", "3")
                .withProperty("camunda.client.rest-address", "http://gateway:8080"),
            List.of(
                "load-tester.starter.threads=3", "camunda.client.rest-address=http://gateway:8080"),
            NOTHING),
        argumentSet(
            "the default of a setting that is not set",
            new MockEnvironment(),
            List.of(
                "load-tester.starter.rate=300",
                "load-tester.starter.process-id=benchmark",
                "load-tester.monitor-data-availability-interval=250ms",
                "camunda.client.enabled=true"),
            NOTHING),
        argumentSet(
            "every job worker default",
            new MockEnvironment()
                .withProperty("camunda.client.worker.defaults.stream-inactivity-timeout", "45s")
                .withProperty("camunda.client.worker.defaults.max-retries", "2")
                .withProperty("camunda.client.worker.defaults.max-jobs-active", "30")
                .withProperty("camunda.client.worker.defaults.poll-interval", "100ms")
                .withProperty("camunda.client.worker.defaults.fetch-variables", "a,b"),
            List.of(
                "camunda.client.worker.defaults.stream-inactivity-timeout=45s",
                "camunda.client.worker.defaults.max-retries=2",
                "camunda.client.worker.defaults.max-jobs-active=30",
                "camunda.client.worker.defaults.poll-interval=100ms",
                "camunda.client.worker.defaults.fetch-variables=a,b"),
            NOTHING),
        argumentSet(
            "the worker overrides by their name",
            new MockEnvironment()
                .withProperty("camunda.client.worker.override.benchmark-task.max-jobs-active", "5")
                .withProperty("camunda.client.worker.override.other-task.timeout", "2m"),
            List.of(
                "camunda.client.worker.override.benchmark-task.max-jobs-active=5",
                "camunda.client.worker.override.other-task.timeout=2m"),
            NOTHING),
        argumentSet(
            "the message and request limits of the client",
            new MockEnvironment()
                .withProperty("camunda.client.max-message-size", "10MB")
                .withProperty("camunda.client.message-time-to-live", "2h")
                .withProperty("camunda.client.request-timeout-offset", "1500ms")
                .withProperty("camunda.client.prefix-physical-tenant-path", "false"),
            List.of(
                "camunda.client.max-message-size=10485760B",
                "camunda.client.message-time-to-live=2h",
                "camunda.client.request-timeout-offset=1500ms",
                "camunda.client.prefix-physical-tenant-path=false"),
            NOTHING),
        argumentSet(
            "values the way they are configured",
            new MockEnvironment()
                .withProperty("load-tester.starter.rate", "1.5")
                .withProperty("load-tester.starter.rate-duration", "1000ms")
                .withProperty("load-tester.starter.with-results-timeout", "PT90S")
                .withProperty("load-tester.starter.workload-model", "CLOSED")
                .withProperty("camunda.client.mode", "self-managed")
                .withProperty("camunda.client.auth.method", "oidc"),
            List.of(
                "load-tester.starter.rate=1.5",
                "load-tester.starter.rate-duration=1s",
                "load-tester.starter.with-results-timeout=90s",
                "load-tester.starter.workload-model=closed",
                "camunda.client.mode=self-managed",
                "camunda.client.auth.method=oidc"),
            NOTHING));
  }

  static Stream<Arguments> durations() {
    return Stream.of(
        argumentSet(
            "a duration with a fraction of a millisecond, not rounded",
            new MockEnvironment()
                .withProperty("load-tester.starter.rate-duration", "PT0.0015S")
                .withProperty("load-tester.starter.with-results-timeout", "PT0.0005S"),
            List.of(
                "load-tester.starter.rate-duration=PT0.0015S",
                "load-tester.starter.with-results-timeout=PT0.0005S"),
            NOTHING),
        argumentSet(
            "the durations of the client that its builder cuts to whole milliseconds, as cut",
            new MockEnvironment()
                .withProperty("camunda.client.connect-timeout", "PT0.0005S")
                .withProperty("camunda.client.keep-alive", "PT1.0015S")
                .withProperty("camunda.client.message-time-to-live", "PT1.9999S")
                .withProperty("camunda.client.request-timeout", "PT2.5004S")
                .withProperty("camunda.client.request-timeout-offset", "PT0.0009S")
                .withProperty("camunda.client.worker.defaults.poll-interval", "PT0.0015S"),
            List.of(
                "camunda.client.connect-timeout=0ms",
                "camunda.client.keep-alive=1001ms",
                "camunda.client.message-time-to-live=1999ms",
                "camunda.client.request-timeout=2500ms",
                "camunda.client.request-timeout-offset=0ms",
                "camunda.client.worker.defaults.poll-interval=1ms"),
            List.of("PT0.0005S", "PT1.0015S", "PT1.9999S", "PT2.5004S", "PT0.0009S", "PT0.0015S")),
        argumentSet(
            "the durations of the load tester that it cuts to whole milliseconds, as cut",
            new MockEnvironment()
                .withProperty("load-tester.monitor-data-availability-interval", "PT0.0005S")
                .withProperty("load-tester.worker.completion-delay", "PT1.0015S")
                .withProperty("load-tester.optimize.initial-delay", "PT2.9999S")
                .withProperty("load-tester.optimize.evaluation-interval", "PT60.0004S"),
            List.of(
                "load-tester.monitor-data-availability-interval=0ms",
                "load-tester.worker.completion-delay=1001ms",
                "load-tester.optimize.initial-delay=2999ms",
                "load-tester.optimize.evaluation-interval=1m"),
            List.of("PT0.0005S", "PT1.0015S", "PT2.9999S", "PT60.0004S")),
        argumentSet(
            "the durations of the worker defaults and of a worker override that are cut, as cut",
            new MockEnvironment()
                .withProperty("camunda.client.worker.defaults.poll-interval", "PT0.0015S")
                .withProperty("camunda.client.worker.defaults.request-timeout", "PT5.0015S")
                .withProperty("camunda.client.worker.defaults.stream-timeout", "PT30.0015S")
                .withProperty("camunda.client.worker.defaults.retry-backoff", "PT0.0007S")
                .withProperty(
                    "camunda.client.worker.override.plain-task.poll-interval", "PT0.0005S")
                .withProperty(
                    "camunda.client.worker.override.plain-task.request-timeout", "PT6.0025S")
                .withProperty(
                    "camunda.client.worker.override.plain-task.stream-timeout", "PT40.0025S")
                .withProperty(
                    "camunda.client.worker.override.plain-task.retry-backoff", "PT0.0003S")
                .withProperty("camunda.client.worker.override[Aa task].poll-interval", "PT0.0009S"),
            List.of(
                "camunda.client.worker.defaults.poll-interval=1ms",
                "camunda.client.worker.defaults.request-timeout=5001ms",
                "camunda.client.worker.defaults.stream-timeout=30001ms",
                "camunda.client.worker.defaults.retry-backoff=0ms",
                "camunda.client.worker.override.plain-task.poll-interval=0ms",
                "camunda.client.worker.override.plain-task.request-timeout=6002ms",
                "camunda.client.worker.override.plain-task.stream-timeout=40002ms",
                "camunda.client.worker.override.plain-task.retry-backoff=0ms",
                "camunda.client.worker.override.****.poll-interval=0ms"),
            List.of(
                "PT0.0015S",
                "PT5.0015S",
                "PT30.0015S",
                "PT0.0007S",
                "PT0.0005S",
                "PT6.0025S",
                "PT40.0025S",
                "PT0.0003S",
                "PT0.0009S")),
        argumentSet(
            "the durations of a worker that it uses at full precision",
            new MockEnvironment()
                .withProperty("camunda.client.worker.defaults.timeout", "PT30.0005S")
                .withProperty(
                    "camunda.client.worker.defaults.stream-inactivity-timeout", "PT4.0005S")
                .withProperty("camunda.client.worker.override.plain-task.timeout", "PT31.0005S")
                .withProperty(
                    "camunda.client.worker.override.plain-task.stream-inactivity-timeout",
                    "PT5.0005S"),
            List.of(
                "camunda.client.worker.defaults.timeout=PT30.0005S",
                "camunda.client.worker.defaults.stream-inactivity-timeout=PT4.0005S",
                "camunda.client.worker.override.plain-task.timeout=PT31.0005S",
                "camunda.client.worker.override.plain-task.stream-inactivity-timeout=PT5.0005S"),
            NOTHING),
        argumentSet(
            "a client duration of a named client that differs only below the millisecond",
            new MockEnvironment()
                .withProperty("camunda.client.connect-timeout", "PT0.0007S")
                .withProperty("camunda.clients.main.primary", "true")
                .withProperty("camunda.clients.main.connect-timeout", "PT0.0005S"),
            List.of("camunda.client.connect-timeout=0ms", "camunda.clients.main.primary=true"),
            List.of("camunda.clients.main.connect-timeout")));
  }

  static Stream<Arguments> waysOfConfiguringASetting() {
    return Stream.of(
        argumentSet(
            "the shared physical tenant id as the application uses it",
            new MockEnvironment().withProperty("camunda.client.physical-tenant-id", " finance "),
            List.of("camunda.client.physical-tenant-id=finance"),
            NOTHING),
        argumentSet(
            "a setting that an environment variable sets",
            withVariables(
                new MockEnvironment(),
                Map.of(
                    "CAMUNDA_CLIENT_REST_ADDRESS", "http://gateway:8080",
                    "CAMUNDA_CLIENT_KEEP_ALIVE", "9s",
                    "LOAD_TESTER_STARTER_RATE", "500")),
            List.of(
                "camunda.client.rest-address=http://gateway:8080",
                "camunda.client.keep-alive=9s",
                "load-tester.starter.rate=500"),
            NOTHING),
        argumentSet(
            "the value of an environment variable that overrides a property",
            withVariables(
                new MockEnvironment()
                    .withProperty("camunda.client.rest-address", "http://property:8080"),
                Map.of("CAMUNDA_CLIENT_REST_ADDRESS", "http://variable:8080")),
            List.of("camunda.client.rest-address=http://variable:8080"),
            List.of("http://property:8080")),
        argumentSet(
            "a setting that is given by a placeholder",
            new MockEnvironment()
                .withProperty("camunda.client.rest-address", "${GATEWAY:http://fallback:8080}")
                .withProperty("load-tester.starter.threads", "${THREADS}")
                .withProperty("THREADS", "7"),
            List.of(
                "camunda.client.rest-address=http://fallback:8080",
                "load-tester.starter.threads=7"),
            NOTHING));
  }

  static Stream<Arguments> lists() {
    return Stream.of(
        argumentSet(
            "the extra BPMN models of indexed properties",
            new MockEnvironment()
                .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
                .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/second.bpmn"),
            List.of("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,bpmn/second.bpmn"),
            NOTHING),
        argumentSet(
            "the extra BPMN models of a comma separated value",
            new MockEnvironment()
                .withProperty(
                    "load-tester.starter.extra-bpmn-models", "bpmn/first.bpmn, bpmn/second.bpmn"),
            List.of("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,bpmn/second.bpmn"),
            NOTHING),
        argumentSet(
            "a list with an entry that holds a comma, so its entries can be told apart",
            new MockEnvironment()
                .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first,second.bpmn")
                .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/third.bpmn"),
            List.of("load-tester.starter.extra-bpmn-models=****"),
            NOTHING),
        argumentSet(
            "the entry of a list that is not plain text",
            new MockEnvironment()
                .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
                .withProperty(
                    "load-tester.starter.extra-bpmn-models[1]", "bpmn/second?x=" + SECRET),
            List.of("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,****"),
            NOTHING),
        argumentSet(
            "a list with an entry that starts with a space, so its entries are not set apart",
            new MockEnvironment()
                .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
                .withProperty("load-tester.starter.extra-bpmn-models[1]", " bpmn/second.bpmn"),
            List.of("load-tester.starter.extra-bpmn-models=****"),
            NOTHING));
  }

  static Stream<Arguments> textThatIsNotPlain() {
    return Stream.of(
        argumentSet(
            "a value that is neither plain text nor an address",
            new MockEnvironment().withProperty("load-tester.worker.message-name", "ready?#1"),
            List.of("load-tester.worker.message-name=****"),
            NOTHING),
        argumentSet(
            "a value with line breaks",
            new MockEnvironment()
                .withProperty("load-tester.starter.payload-path", "first\nsecond\r\nthird"),
            List.of("load-tester.starter.payload-path=****"),
            NOTHING),
        argumentSet(
            "a value that holds the separator of the entries of the line",
            new MockEnvironment()
                .withProperty("load-tester.worker.message-name", "ready, steady")
                .withProperty("load-tester.starter.payload-path", "first, second"),
            List.of(
                "load-tester.worker.message-name=****", "load-tester.starter.payload-path=****"),
            NOTHING),
        argumentSet(
            "the relative path of a setting that is not an address",
            new MockEnvironment()
                .withProperty("load-tester.starter.payload-path", "bpmn/big_payload.json"),
            List.of("load-tester.starter.payload-path=bpmn/big_payload.json"),
            NOTHING),
        argumentSet(
            "a value with a placeholder that cannot be resolved",
            new MockEnvironment()
                .withProperty(
                    "load-tester.optimize.base-url", "https://user:" + SECRET + "@${MISSING}")
                .withProperty("load-tester.starter.threads", "3"),
            List.of("load-tester.optimize.base-url=****", "load-tester.starter.threads=3"),
            NOTHING));
  }

  static Stream<Arguments> starterAndWorker() {
    return Stream.of(
        argumentSet(
            "the settings of the starter and the worker when neither profile is active",
            new MockEnvironment(),
            List.of("load-tester.starter.threads=2", "load-tester.worker.completion-delay=300ms"),
            NOTHING),
        argumentSet(
            "no settings of the worker in the starter",
            withProfile(new MockEnvironment(), "starter"),
            List.of("load-tester.starter.threads=2"),
            List.of("load-tester.worker.")),
        argumentSet(
            "no settings of the starter in the worker",
            withProfile(new MockEnvironment(), "worker"),
            List.of("load-tester.worker.completion-delay=300ms"),
            List.of("load-tester.starter.")),
        argumentSet(
            "the derived max in-flight requests of the starter, with the defaults",
            withProfile(new MockEnvironment(), "starter"),
            List.of("load-tester.starter.max-in-flight-requests=3000"),
            NOTHING),
        argumentSet(
            "the settings when the rate duration is zero",
            withProfile(
                new MockEnvironment()
                    .withProperty("load-tester.starter.rate", "100")
                    .withProperty("load-tester.starter.rate-duration", "0s")
                    .withProperty("camunda.client.rest-address", "http://gateway:8080"),
                "starter"),
            List.of(
                "load-tester.starter.rate-per-second=Infinity",
                "load-tester.starter.rate-duration=0ms",
                "camunda.client.rest-address=http://gateway:8080"),
            NOTHING),
        argumentSet(
            "no max in-flight requests outside the starter",
            withProfile(
                new MockEnvironment().withProperty("load-tester.starter.rate", "100"), "worker"),
            NOTHING,
            List.of("max-in-flight-requests")));
  }

  static Stream<Arguments> namedClients() {
    return Stream.of(
        argumentSet(
            "the settings of each named client that differ from the shared ones",
            new MockEnvironment()
                .withProperty("camunda.client.request-timeout", "5s")
                .withProperty("camunda.client.keep-alive", "9s")
                .withProperty("camunda.clients.main.primary", "true")
                .withProperty("camunda.clients.main.request-timeout", "3s")
                .withProperty("camunda.clients.query.primary", "false"),
            List.of(
                "camunda.client.request-timeout=5s",
                "camunda.clients.main.primary=true",
                "camunda.clients.main.request-timeout=3s",
                "camunda.clients.query.primary=false"),
            List.of("camunda.clients.query.request-timeout", "camunda.clients.main.keep-alive")),
        argumentSet(
            "a setting that a named client clears, as unset",
            new MockEnvironment()
                .withProperty("camunda.client.physical-tenant-id", "finance")
                .withProperty("camunda.clients.main.primary", "true")
                .withProperty("camunda.clients.main.physical-tenant-id", " ")
                .withProperty("camunda.clients.query.primary", "false"),
            List.of(
                "camunda.client.physical-tenant-id=finance",
                "camunda.clients.main.physical-tenant-id=<unset>"),
            List.of("camunda.clients.query.physical-tenant-id")),
        argumentSet(
            "an address of a named client that differs only where it is not printed",
            new MockEnvironment()
                .withProperty("camunda.client.rest-address", "http://gateway:8080/blue")
                .withProperty("camunda.client.grpc-address", "http://gateway:26500")
                .withProperty("camunda.clients.main.primary", "true")
                .withProperty("camunda.clients.main.rest-address", "http://gateway:8080/green")
                .withProperty(
                    "camunda.clients.main.grpc-address", "http://" + SECRET + "@gateway:26500")
                .withProperty("camunda.clients.query.primary", "false"),
            List.of(
                "camunda.client.rest-address=http://gateway:8080/****",
                "camunda.clients.main.rest-address=http://gateway:8080/****",
                "camunda.clients.main.grpc-address=http://gateway:26500"),
            List.of(
                "camunda.clients.query.rest-address",
                "camunda.clients.query.grpc-address",
                "blue",
                "green")),
        argumentSet(
            "no blank shared physical tenant id for any client",
            new MockEnvironment()
                .withProperty("camunda.client.physical-tenant-id", " ")
                .withProperty("camunda.clients.main.primary", "true")
                .withProperty("camunda.clients.query.primary", "false"),
            List.of("camunda.clients.main.primary=true"),
            List.of("physical-tenant-id")),
        argumentSet(
            "no named clients when only the shared client is configured",
            new MockEnvironment().withProperty("camunda.client.request-timeout", "5s"),
            NOTHING,
            List.of("camunda.clients")));
  }

  static Stream<Arguments> settingsThatAreNotPrinted() {
    return Stream.of(
        argumentSet(
            "settings outside the load tester and the clients",
            new MockEnvironment()
                .withProperty("spring.application.name", "outside")
                .withProperty("server.port", "9999")
                .withProperty("camunda.other.thing", "outside")
                .withProperty("load-tester-other.thing", "outside"),
            NOTHING,
            List.of("outside", "9999", "spring", "server")),
        argumentSet(
            "a setting that nothing reads",
            new MockEnvironment()
                .withProperty("load-tester.starter.brand-new-setting", "unread")
                .withProperty("camunda.client.brand-new-setting", "unread")
                .withProperty("camunda.client.worker.defaults.brand-new-setting", "unread"),
            NOTHING,
            List.of("brand-new-setting", "unread")),
        argumentSet(
            "a setting that no properties class defines",
            new MockEnvironment()
                .withProperty("camunda.client.api-key", SECRET)
                .withProperty("camunda.client.auth.new-credential", SECRET)
                .withProperty("camunda.client.worker.defaults.token", SECRET)
                .withProperty("camunda.clients.query.password", SECRET)
                .withProperty("load-tester.starter.password", SECRET)
                .withProperty("load-tester.optimize.token", SECRET),
            NOTHING,
            NOTHING),
        argumentSet(
            "a setting of a credential section that an environment variable sets",
            withVariables(
                new MockEnvironment(),
                Map.of(
                    "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET", SECRET,
                    "CAMUNDA_CLIENT_AUTH_PASSWORD", SECRET,
                    "CAMUNDA_CLIENT_MTLS_KEY_PASSPHRASE", SECRET,
                    "CAMUNDA_CLIENTS_QUERY_AUTH_CLIENT_SECRET", SECRET,
                    "CAMUNDA_CLIENTS_MY_CLIENT_AUTH_CLIENT_SECRET", SECRET,
                    "LOAD_TESTER_OPTIMIZE_CLIENT_SECRET", SECRET)),
            NOTHING,
            NOTHING));
  }
}
