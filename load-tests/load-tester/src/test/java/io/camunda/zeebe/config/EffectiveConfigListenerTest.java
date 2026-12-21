/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import jakarta.annotation.PostConstruct;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.context.event.ApplicationPreparedEvent;
import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;
import org.springframework.mock.env.MockEnvironment;

class EffectiveConfigListenerTest {

  private static final String SECRET = "s3cr3t-sentinel";

  @Test
  void shouldDescribeTheLoadTesterAndClientProperties() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.threads", "3")
            .withProperty("camunda.client.rest-address", "http://gateway:8080");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.threads=3", "camunda.client.rest-address=http://gateway:8080");
  }

  @Test
  void shouldDescribeTheDefaultOfASettingThatIsNotSet() {
    // given
    final var environment = new MockEnvironment();

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.rate=300",
            "load-tester.starter.process-id=benchmark",
            "load-tester.monitor-data-availability-interval=250ms",
            "camunda.client.enabled=true");
  }

  @Test
  void shouldDescribeEveryJobWorkerDefault() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.defaults.stream-inactivity-timeout", "45s")
            .withProperty("camunda.client.worker.defaults.max-retries", "2")
            .withProperty("camunda.client.worker.defaults.max-jobs-active", "30")
            .withProperty("camunda.client.worker.defaults.poll-interval", "100ms")
            .withProperty("camunda.client.worker.defaults.fetch-variables", "a,b");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.worker.defaults.stream-inactivity-timeout=45s",
            "camunda.client.worker.defaults.max-retries=2",
            "camunda.client.worker.defaults.max-jobs-active=30",
            "camunda.client.worker.defaults.poll-interval=100ms",
            "camunda.client.worker.defaults.fetch-variables=a,b");
  }

  @Test
  void shouldDescribeTheWorkerOverridesByTheirName() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.override.benchmark-task.max-jobs-active", "5")
            .withProperty("camunda.client.worker.override.other-task.timeout", "2m");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.worker.override.benchmark-task.max-jobs-active=5",
            "camunda.client.worker.override.other-task.timeout=2m");
  }

  @Test
  void shouldDescribeTheMessageAndRequestLimitsOfTheClient() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.max-message-size", "10MB")
            .withProperty("camunda.client.message-time-to-live", "2h")
            .withProperty("camunda.client.request-timeout-offset", "1500ms")
            .withProperty("camunda.client.prefix-physical-tenant-path", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.max-message-size=10485760B",
            "camunda.client.message-time-to-live=2h",
            "camunda.client.request-timeout-offset=1500ms",
            "camunda.client.prefix-physical-tenant-path=false");
  }

  @Test
  void shouldDescribeValuesTheWayTheyAreConfigured() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "1.5")
            .withProperty("load-tester.starter.rate-duration", "1000ms")
            .withProperty("load-tester.starter.with-results-timeout", "PT90S")
            .withProperty("load-tester.starter.workload-model", "CLOSED")
            .withProperty("camunda.client.mode", "self-managed")
            .withProperty("camunda.client.auth.method", "oidc");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.rate=1.5",
            "load-tester.starter.rate-duration=1s",
            "load-tester.starter.with-results-timeout=90s",
            "load-tester.starter.workload-model=closed",
            "camunda.client.mode=self-managed",
            "camunda.client.auth.method=oidc");
  }

  @Test
  void shouldDescribeADurationWithAFractionOfAMillisecondWithoutRoundingIt() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate-duration", "PT0.0015S")
            .withProperty("load-tester.starter.with-results-timeout", "PT0.0005S");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.rate-duration=PT0.0015S",
            "load-tester.starter.with-results-timeout=PT0.0005S");
  }

  @Test
  void shouldDescribeASettingOnceUnderItsDashedNameWhicheverWayItIsSpelled() {
    // given
    final var spellings =
        List.of(
            "camunda.client.rest-address",
            "camunda.client.restAddress",
            "camunda.client.rest_address");

    for (final var spelling : spellings) {
      final var environment = new MockEnvironment().withProperty(spelling, "http://gateway:8080");

      // when
      final var description = EffectiveConfigListener.describe(environment);

      // then
      assertThat(entriesOf(description))
          .as(spelling)
          .filteredOn(entry -> entry.contains("rest-address"))
          .containsExactly("camunda.client.rest-address=http://gateway:8080");
    }
  }

  @Test
  void shouldDescribeASettingThatAnEnvironmentVariableSets() {
    // given
    final var environment = new MockEnvironment();
    withVariables(
        environment,
        Map.of(
            "CAMUNDA_CLIENT_REST_ADDRESS", "http://gateway:8080",
            "CAMUNDA_CLIENT_KEEP_ALIVE", "9s",
            "LOAD_TESTER_STARTER_RATE", "500"));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.rest-address=http://gateway:8080",
            "camunda.client.keep-alive=9s",
            "load-tester.starter.rate=500");
  }

  @Test
  void shouldDescribeTheValueOfAnEnvironmentVariableOverridingAProperty() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.rest-address", "http://property:8080");
    withVariables(environment, Map.of("CAMUNDA_CLIENT_REST_ADDRESS", "http://variable:8080"));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .filteredOn(entry -> entry.contains("rest-address"))
        .containsExactly("camunda.client.rest-address=http://variable:8080");
  }

  @Test
  void shouldDescribeASettingThatIsGivenByAPlaceholder() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "${GATEWAY:http://fallback:8080}")
            .withProperty("load-tester.starter.threads", "${THREADS}")
            .withProperty("THREADS", "7");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.rest-address=http://fallback:8080", "load-tester.starter.threads=7");
  }

  @Test
  @Timeout(30)
  void shouldDescribeASettingThatIsGivenByItsLegacyName() {
    // given
    final var logged = new ArrayList<String>();
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void log(final String description) {
            logged.add(description);
          }
        };

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run("--zeebe.client.job.poll-interval=7s")) {

      // then
      assertThat(logged)
          .singleElement()
          .satisfies(
              line ->
                  assertThat(entriesOf(line))
                      .contains("camunda.client.worker.defaults.poll-interval=7s")
                      .noneMatch(entry -> entry.startsWith("zeebe.")));
    }
  }

  @Test
  void shouldNotDescribeSettingsOutsideTheLoadTesterAndTheClients() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("spring.application.name", "outside")
            .withProperty("server.port", "9999")
            .withProperty("camunda.other.thing", "outside")
            .withProperty("load-tester-other.thing", "outside");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("outside", "9999", "spring", "server");
  }

  @Test
  void shouldNotDescribeASettingThatNothingReads() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.brand-new-setting", "unread")
            .withProperty("camunda.client.brand-new-setting", "unread")
            .withProperty("camunda.client.worker.defaults.brand-new-setting", "unread");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("brand-new-setting", "unread");
  }

  @Test
  void shouldWalkTheSettingsOfAnyPropertiesClassWithoutAListOfThem() {
    // given
    final var properties = new SettingsOfAnyClass();

    // when
    final var settings = EffectiveConfigListener.walk(properties);

    // then
    assertThat(settings.printed().keySet())
        .containsExactlyInAnyOrder(
            "threads", "names", "section.timeout", "sections.first.timeout", "mode");
    assertThat(settings.notPrinted()).containsExactlyInAnyOrder("headers", "blob", "objects");
    assertThat(EffectiveConfigListener.printed(properties))
        .containsEntry("threads", "2")
        .containsEntry("names", "a,b")
        .containsEntry("section.timeout", "5s")
        .containsEntry("sections.first.timeout", "5s")
        .containsEntry("mode", "first-mode")
        .doesNotContainKeys("headers", "blob", "objects");
  }

  @Test
  void shouldNeverPrintASettingOfACredentialSectionWhicheverWayItIsSpelled() {
    // given
    final var spellings =
        List.of(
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
            "load-tester.optimize.audience");

    // when
    final var leaks =
        spellings.stream()
            .filter(
                spelling -> {
                  final var environment = new MockEnvironment().withProperty(spelling, SECRET);
                  return EffectiveConfigListener.describe(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  @Test
  void shouldNeverPrintASettingOfACredentialSectionGivenAsAnEnvironmentVariable() {
    // given
    final var environment = new MockEnvironment();
    withVariables(
        environment,
        Map.of(
            "CAMUNDA_CLIENT_AUTH_CLIENT_SECRET", SECRET,
            "CAMUNDA_CLIENT_AUTH_PASSWORD", SECRET,
            "CAMUNDA_CLIENT_MTLS_KEY_PASSPHRASE", SECRET,
            "CAMUNDA_CLIENTS_QUERY_AUTH_CLIENT_SECRET", SECRET,
            "CAMUNDA_CLIENTS_MY_CLIENT_AUTH_CLIENT_SECRET", SECRET,
            "LOAD_TESTER_OPTIMIZE_CLIENT_SECRET", SECRET));

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain(SECRET);
  }

  @Test
  void shouldNeverPrintASettingThatNoPropertiesClassDefines() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.api-key", SECRET)
            .withProperty("camunda.client.auth.new-credential", SECRET)
            .withProperty("camunda.client.worker.defaults.token", SECRET)
            .withProperty("camunda.clients.query.password", SECRET)
            .withProperty("load-tester.starter.password", SECRET)
            .withProperty("load-tester.optimize.token", SECRET);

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
    assertThat(entriesOf(description))
        .filteredOn(entry -> entry.startsWith("camunda.client.auth."))
        .containsExactly("camunda.client.auth.method=oidc");
    assertThat(description).doesNotContain(SECRET);
  }

  @Test
  void shouldDescribeTheSettingsOfEachNamedClientThatDifferFromTheSharedOnes() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.request-timeout", "5s")
            .withProperty("camunda.client.keep-alive", "9s")
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.main.request-timeout", "3s")
            .withProperty("camunda.clients.query.primary", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.request-timeout=5s",
            "camunda.clients.main.primary=true",
            "camunda.clients.main.request-timeout=3s",
            "camunda.clients.query.primary=false")
        .doesNotContain("camunda.clients.query.request-timeout=5s")
        .noneMatch(entry -> entry.startsWith("camunda.clients.main.keep-alive"));
  }

  @Test
  void shouldDescribeASettingThatANamedClientClearsAsUnset() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.physical-tenant-id", "finance")
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.main.physical-tenant-id", " ")
            .withProperty("camunda.clients.query.primary", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.physical-tenant-id=finance",
            "camunda.clients.main.physical-tenant-id=<unset>")
        .noneMatch(entry -> entry.startsWith("camunda.clients.query.physical-tenant-id"));
  }

  @Test
  void shouldDescribeAnAddressOfANamedClientThatDiffersOnlyWhereTheAddressIsNotPrinted() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://gateway:8080/blue")
            .withProperty("camunda.client.grpc-address", "http://gateway:26500")
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.main.rest-address", "http://gateway:8080/green")
            .withProperty(
                "camunda.clients.main.grpc-address", "http://" + SECRET + "@gateway:26500")
            .withProperty("camunda.clients.query.primary", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.rest-address=http://gateway:8080/****",
            "camunda.clients.main.rest-address=http://gateway:8080/****",
            "camunda.clients.main.grpc-address=http://gateway:26500")
        .noneMatch(entry -> entry.startsWith("camunda.clients.query.rest-address"))
        .noneMatch(entry -> entry.startsWith("camunda.clients.query.grpc-address"));
    assertThat(description).doesNotContain("blue", "green", SECRET);
  }

  @Test
  void shouldDescribeTheSharedPhysicalTenantIdAsTheApplicationUsesIt() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.physical-tenant-id", " finance ");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("camunda.client.physical-tenant-id=finance");
  }

  @Test
  void shouldNotDescribeABlankSharedPhysicalTenantIdForAnyClient() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.physical-tenant-id", " ")
            .withProperty("camunda.clients.main.primary", "true")
            .withProperty("camunda.clients.query.primary", "false");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .noneMatch(entry -> entry.contains("physical-tenant-id"))
        .contains("camunda.clients.main.primary=true");
  }

  @Test
  void shouldNotDescribeNamedClientsWhenOnlyTheSharedClientIsConfigured() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.request-timeout", "5s");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("camunda.clients");
  }

  @Test
  void shouldNotLetTheNameOfAWorkerOverrideBreakTheLine() {
    // given
    final var names = List.of("alpha\nbravo", "charlie delta");

    for (final var name : names) {
      final var environment =
          new MockEnvironment()
              .withProperty("camunda.client.worker.override[" + name + "].max-jobs-active", "6")
              .withProperty("camunda.client.worker.override.plain-task.max-jobs-active", "7");

      // when
      final var description = EffectiveConfigListener.describe(environment);

      // then
      assertThat(description).doesNotContain("\n", "alpha", "bravo", "charlie delta");
      assertThat(entriesOf(description))
          .contains("camunda.client.worker.override.plain-task.max-jobs-active=7")
          .anyMatch(
              entry ->
                  entry.matches(
                      "camunda\\.client\\.worker\\.override\\.\\*{4}[0-9a-f]{8}\\.max-jobs-active=6"));
    }
  }

  @Test
  void shouldDescribeEveryWorkerOverrideWhoseNameIsNotPrinted() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.worker.override[charlie delta].max-jobs-active", "8")
            .withProperty("camunda.client.worker.override[alpha\nbravo].max-jobs-active", "6")
            .withProperty("camunda.client.worker.override[echo\tfoxtrot].max-jobs-active", "9")
            .withProperty("camunda.client.worker.override.plain-task.max-jobs-active", "7");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .filteredOn(entry -> entry.startsWith("camunda.client.worker.override.****"))
        .hasSize(3)
        .allMatch(entry -> entry.matches(".*\\*{4}[0-9a-f]{8}\\.max-jobs-active=[689]"))
        .extracting(entry -> entry.substring(entry.length() - 1))
        .containsExactlyInAnyOrder("6", "8", "9");
    assertThat(entriesOf(description))
        .contains("camunda.client.worker.override.plain-task.max-jobs-active=7");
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
    final var shared =
        entriesOf(description).stream()
            .filter(entry -> entry.startsWith("camunda.client.worker.override."))
            .toList();
    final var named =
        entriesOf(description).stream()
            .filter(entry -> entry.startsWith("camunda.clients.main.worker.override."))
            .toList();
    assertThat(shared).hasSize(1).allMatch(entry -> entry.endsWith(".max-jobs-active=6"));
    assertThat(named).hasSize(1).allMatch(entry -> entry.endsWith(".max-jobs-active=8"));
    assertThat(named.get(0).substring("camunda.clients.main.".length()))
        .isNotEqualTo(shared.get(0).substring("camunda.client.".length()));
  }

  @Test
  void shouldNotDescribeTheSettingsOfTheWorkerInTheStarter() {
    // given
    final var environment = new MockEnvironment();
    environment.setActiveProfiles("starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.starter.threads=2")
        .noneMatch(entry -> entry.startsWith("load-tester.worker."));
  }

  @Test
  void shouldNotDescribeTheSettingsOfTheStarterInTheWorker() {
    // given
    final var environment = new MockEnvironment();
    environment.setActiveProfiles("worker");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.worker.completion-delay=300ms")
        .noneMatch(entry -> entry.startsWith("load-tester.starter."));
  }

  @Test
  void shouldDescribeTheSettingsOfTheStarterAndTheWorkerWhenNeitherProfileIsActive() {
    // given
    final var environment = new MockEnvironment();

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.starter.threads=2", "load-tester.worker.completion-delay=300ms");
  }

  @Test
  void shouldDescribeTheDerivedMaxInFlightRequestsOfTheStarterIncludingTheDefaults() {
    // given
    final var environment = new MockEnvironment();
    environment.setActiveProfiles("starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("load-tester.starter.max-in-flight-requests=3000");
  }

  @Test
  void shouldDescribeTheMaxInFlightRequestsOfTheConfiguredWorkloadModel() {
    // given
    final var open =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.workload-model", "open");
    final var closed =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.workload-model", "closed");
    open.setActiveProfiles("starter");
    closed.setActiveProfiles("starter");

    // when / then
    assertThat(entriesOf(EffectiveConfigListener.describe(open)))
        .contains("load-tester.starter.max-in-flight-requests=1000");
    assertThat(entriesOf(EffectiveConfigListener.describe(closed)))
        .contains("load-tester.starter.max-in-flight-requests=100");
  }

  @Test
  void shouldDescribeTheMaxInFlightRequestsOfTheRatePerSecondOfTheRateDuration() {
    // given
    final var closed =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.rate-duration", "10s")
            .withProperty("load-tester.starter.workload-model", "closed");
    final var open =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.rate-duration", "10s")
            .withProperty("load-tester.starter.workload-model", "open");
    closed.setActiveProfiles("starter");
    open.setActiveProfiles("starter");

    // when / then
    assertThat(entriesOf(EffectiveConfigListener.describe(closed)))
        .contains(
            "load-tester.starter.max-in-flight-requests=10",
            "load-tester.starter.rate-duration=10s");
    assertThat(entriesOf(EffectiveConfigListener.describe(open)))
        .contains("load-tester.starter.max-in-flight-requests=100");
  }

  @Test
  void shouldDescribeTheSettingsWhenTheRateDurationIsZero() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.rate", "100")
            .withProperty("load-tester.starter.rate-duration", "0s")
            .withProperty("camunda.client.rest-address", "http://gateway:8080");
    environment.setActiveProfiles("starter");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "load-tester.starter.rate-per-second=Infinity",
            "load-tester.starter.rate-duration=0ms",
            "camunda.client.rest-address=http://gateway:8080");
  }

  @Test
  void shouldNotDescribeTheMaxInFlightRequestsOutsideTheStarter() {
    // given
    final var environment = new MockEnvironment().withProperty("load-tester.starter.rate", "100");
    environment.setActiveProfiles("worker");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain("max-in-flight-requests");
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfIndexedProperties() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
            .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/second.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,bpmn/second.bpmn");
  }

  @Test
  void shouldDescribeTheExtraBpmnModelsOfACommaSeparatedValue() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "load-tester.starter.extra-bpmn-models", "bpmn/first.bpmn, bpmn/second.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,bpmn/second.bpmn");
  }

  @Test
  void shouldMaskAListWithAnEntryThatHoldsACommaSoTheEntriesCanBeToldApart() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first,second.bpmn")
            .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/third.bpmn");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("load-tester.starter.extra-bpmn-models=****");
  }

  @Test
  void shouldMaskTheEntryOfAListThatIsNotPlainText() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.extra-bpmn-models[0]", "bpmn/first.bpmn")
            .withProperty("load-tester.starter.extra-bpmn-models[1]", "bpmn/second?x=" + SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description).doesNotContain(SECRET);
    assertThat(entriesOf(description))
        .contains("load-tester.starter.extra-bpmn-models=bpmn/first.bpmn,****");
  }

  @Test
  void shouldRemoveUserInfoFromAddresses() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.grpc-address", "http://user:" + SECRET + "@gateway:26500")
            .withProperty("camunda.client.rest-address", "https://" + SECRET + "@gateway:8080/api");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.grpc-address=http://gateway:26500")
        .contains("camunda.client.rest-address=https://gateway:8080/****");
  }

  @Test
  void shouldRemoveQueryAndFragmentFromAddresses() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.rest-address",
                "https://gateway:8080/api?access_token=" + SECRET + "#" + SECRET)
            .withProperty("camunda.client.grpc-address", "http://gateway:26500?key=" + SECRET);

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.rest-address=https://gateway:8080/****")
        .contains("camunda.client.grpc-address=http://gateway:26500");
  }

  @Test
  void shouldMaskValuesThatAreNeitherPlainTextNorAnAddress() {
    // given
    final var environment =
        new MockEnvironment().withProperty("load-tester.worker.message-name", "ready?#1");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("load-tester.worker.message-name=****");
  }

  @Test
  void shouldKeepTheDescriptionOnOneLine() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.payload-path", "first\nsecond\r\nthird");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("load-tester.starter.payload-path=****");
    assertThat(description).doesNotContain("\n", "\r");
  }

  @Test
  void shouldStillPrintTheRelativePathOfASettingThatIsNotAnAddress() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.starter.payload-path", "bpmn/big_payload.json");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.starter.payload-path=bpmn/big_payload.json");
  }

  @Test
  void shouldMaskAddressesWithAnAtSignThatIsNotUserInfo() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "https://gateway/api?token=x@" + SECRET)
            .withProperty("camunda.client.grpc-address", "https://gateway:26500/#x@" + SECRET)
            .withProperty("load-tester.optimize.base-url", "http://user:12345#tail@gateway:8080")
            .withProperty(
                "load-tester.optimize.keycloak-url", "http://user:12345?tail@keycloak:80");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET, "12345", "tail")
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldMaskAddressesWithMoreThanOneAtSign() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.rest-address", "https://user:alpha@bravo#charlie@gateway:1")
            .withProperty(
                "load-tester.optimize.base-url", "https://user:alpha@bravo/charlie@gateway")
            .withProperty("load-tester.optimize.keycloak-url", "https://user:alpha@bravo@gateway");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain("alpha", "bravo", "charlie")
        .contains("camunda.client.rest-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldMaskAddressesThatHaveNoHost() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.optimize.base-url", "http://user:" + SECRET + "?x=1")
            .withProperty("load-tester.optimize.keycloak-url", "https://user:" + SECRET + "/api");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldNotPrintTheNonRootPathOfAnAddress() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "camunda.client.rest-address", "https://gateway:8080/api/access-token/" + SECRET)
            .withProperty("camunda.client.grpc-address", "https://gateway:26500/line%0Abreak")
            .withProperty("load-tester.optimize.base-url", "http://optimize/a;b=c/d");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .contains("camunda.client.rest-address=https://gateway:8080/****")
        .contains("camunda.client.grpc-address=https://gateway:26500/****")
        .contains("load-tester.optimize.base-url=http://optimize/****")
        .doesNotContain("\n");
  }

  @Test
  void shouldPrintAddressesWithoutAPathOrWithTheRootPathAsTheyAre() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://gateway:8080")
            .withProperty("camunda.client.grpc-address", "http://gateway:26500/");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains(
            "camunda.client.grpc-address=http://gateway:26500/",
            "camunda.client.rest-address=http://gateway:8080");
  }

  @Test
  void shouldMaskTheValueOfAnAddressSettingWhateverItsSyntax() {
    // given
    final var names =
        List.of(
            "camunda.client.rest-address",
            "camunda.client.grpc-address",
            "camunda.clients.query.rest-address",
            "load-tester.optimize.base-url",
            "load-tester.optimize.keycloak-url");
    final var values =
        List.of("/api/access-token/" + SECRET, "api/" + SECRET, SECRET, "gateway:8080/" + SECRET);

    // when
    final var unmasked =
        names.stream()
            .flatMap(name -> values.stream().map(value -> Map.entry(name, value)))
            .filter(
                setting -> {
                  final var environment =
                      new MockEnvironment().withProperty(setting.getKey(), setting.getValue());
                  return describeUnlessItCannotBeBound(environment).contains(SECRET);
                })
            .toList();

    // then
    assertThat(unmasked).isEmpty();
  }

  @Test
  void shouldMaskAddressesWithAPortThatIsOutOfRange() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("camunda.client.rest-address", "http://user:48151623")
            .withProperty("camunda.client.grpc-address", "https://user:48151623/api")
            .withProperty("load-tester.optimize.base-url", "http://user:65536")
            .withProperty("load-tester.optimize.keycloak-url", "http://user:99999999999999999999");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain("48151623", "65536", "99999999999999999999")
        .contains("camunda.client.rest-address=****")
        .contains("camunda.client.grpc-address=****")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldPrintAddressesWithTheHighestValidPort() {
    // given
    final var environment =
        new MockEnvironment().withProperty("camunda.client.rest-address", "http://gateway:65535");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description)).contains("camunda.client.rest-address=http://gateway:65535");
  }

  @Test
  void shouldMaskAddressesThatHaveASchemeButNoSlashesAfterIt() {
    // given
    final var addresses =
        List.of(
            "https:/user:" + SECRET,
            "https:alice:" + SECRET,
            " https:/user:" + SECRET,
            "//user:" + SECRET,
            "user:" + SECRET);

    // when
    final var leaks =
        addresses.stream()
            .filter(
                address -> {
                  final var single =
                      new MockEnvironment().withProperty("load-tester.optimize.base-url", address);
                  return !entriesOf(EffectiveConfigListener.describe(single))
                      .contains("load-tester.optimize.base-url=****");
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  @Test
  void shouldNeverPrintAPasswordPlacedInAnAddress() {
    // given
    final var passwords = List.of("48151623", "s3cr3tsentinel", "alpha@bravo#charlie");
    final var passwordParts = List.of("48151623", "s3cr3tsentinel", "alpha", "bravo", "charlie");
    final var addresses =
        passwords.stream().flatMap(password -> addressesContaining(password).stream()).toList();

    // when
    final var leaks =
        addresses.stream()
            .filter(
                address -> {
                  final var environment =
                      new MockEnvironment().withProperty("load-tester.optimize.base-url", address);
                  final var description = EffectiveConfigListener.describe(environment);
                  return passwordParts.stream().anyMatch(description::contains);
                })
            .toList();

    // then
    assertThat(leaks).isEmpty();
  }

  @Test
  void shouldMaskAddressesThatCannotBeParsedSafely() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty(
                "load-tester.optimize.base-url", "http://user:" + SECRET + "#tail@gateway:1")
            .withProperty(
                "load-tester.optimize.keycloak-url", "//user:" + SECRET + "@gateway:8080");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(description)
        .doesNotContain(SECRET)
        .doesNotContain("tail")
        .contains("load-tester.optimize.base-url=****")
        .contains("load-tester.optimize.keycloak-url=****");
  }

  @Test
  void shouldMaskAValueWithAPlaceholderThatCannotBeResolved() {
    // given
    final var environment =
        new MockEnvironment()
            .withProperty("load-tester.optimize.base-url", "https://user:" + SECRET + "@${MISSING}")
            .withProperty("load-tester.starter.threads", "3");

    // when
    final var description = EffectiveConfigListener.describe(environment);

    // then
    assertThat(entriesOf(description))
        .contains("load-tester.optimize.base-url=****", "load-tester.starter.threads=3");
    assertThat(description).doesNotContain(SECRET);
  }

  @Test
  void shouldNotFailTheStartupWhenAValueCannotBeBound() {
    // given
    final var failures = new ArrayList<String>();
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void logFailure(final String errorType) {
            failures.add(errorType);
          }
        };
    final var environment =
        new MockEnvironment().withProperty("load-tester.starter.rate", "fast " + SECRET);

    // when / then
    assertThatCode(() -> listener.onApplicationEvent(preparedEventOf(environment)))
        .doesNotThrowAnyException();
    assertThat(failures).singleElement().isEqualTo(BindException.class.getName());
  }

  @Test
  void shouldNotFailTheStartupWhenThePropertiesCannotBeRead() {
    // given
    final var listener = new EffectiveConfigListener();

    // when / then
    assertThatCode(() -> listener.onApplicationEvent(unreadableEvent("cannot read")))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldReportAFailureWithoutItsMessage() {
    // given
    final var failures = new ArrayList<String>();
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void logFailure(final String errorType) {
            failures.add(errorType);
          }
        };

    // when
    listener.onApplicationEvent(unreadableEvent("cannot read " + SECRET));

    // then
    assertThat(failures)
        .singleElement()
        .isEqualTo(IllegalStateException.class.getName())
        .satisfies(failure -> assertThat(failure).doesNotContain(SECRET));
  }

  @Test
  @Timeout(30)
  void shouldLogBeforeAnyBeanIsCreated() {
    // given
    final var events = new ArrayList<String>();
    WaitingForTheCluster.events = events;
    final var listener =
        new EffectiveConfigListener() {
          @Override
          void log(final String description) {
            events.add("configuration logged");
          }
        };

    // when
    try (final var ignored =
        new SpringApplicationBuilder(WaitingForTheCluster.class)
            .web(WebApplicationType.NONE)
            .listeners(listener)
            .run()) {

      // then
      assertThat(events).containsExactly("configuration logged", "waiting for the cluster");
    }
  }

  private static List<String> entriesOf(final String description) {
    return List.of(description.split(", "));
  }

  /** A value that a setting of the type of an address cannot take is not bound, so not printed. */
  private static String describeUnlessItCannotBeBound(final ConfigurableEnvironment environment) {
    try {
      return EffectiveConfigListener.describe(environment);
    } catch (final BindException e) {
      return "";
    }
  }

  private static List<String> addressesContaining(final String password) {
    final var addresses = new ArrayList<String>();
    for (final var scheme :
        List.of("http://", "https://", "//", "https:/", "", " http://", "\thttp://")) {
      for (final var separator :
          List.of("", "#tail", "?tail", "/tail", ":tail", "@tail", "%40tail")) {
        addresses.addAll(addressesContaining(password, scheme, separator));
      }
    }
    return addresses;
  }

  private static List<String> addressesContaining(
      final String password, final String scheme, final String separator) {
    final var addresses = new ArrayList<String>();
    for (final var suffix : List.of("", "/api", ":8080", ":8080/api?x=1#y")) {
      addresses.add(scheme + "user:" + password + separator + "@gateway" + suffix);
      addresses.add(scheme + password + separator + "@gateway" + suffix);
      addresses.add(scheme + "gateway" + suffix + "?token=" + password + separator);
      addresses.add(scheme + "gateway" + suffix + "#" + password + separator + "@x");
      addresses.add(scheme + "gateway" + suffix + "?x=a@" + password + separator);
    }
    return addresses;
  }

  private static void withVariables(
      final MockEnvironment environment, final Map<String, Object> variables) {
    environment
        .getPropertySources()
        .addFirst(new SystemEnvironmentPropertySource("systemEnvironment", variables));
  }

  private static ApplicationPreparedEvent unreadableEvent(final String message) {
    return new ApplicationPreparedEvent(
        new SpringApplication(), new String[0], new GenericApplicationContext()) {
      @Override
      public ConfigurableApplicationContext getApplicationContext() {
        throw new IllegalStateException(message);
      }
    };
  }

  private static ApplicationPreparedEvent preparedEventOf(
      final ConfigurableEnvironment environment) {
    final var context = new GenericApplicationContext();
    context.setEnvironment(environment);
    return new ApplicationPreparedEvent(new SpringApplication(), new String[0], context);
  }

  static class WaitingForTheCluster {

    static List<String> events = new ArrayList<>();

    @PostConstruct
    void waitForTheCluster() {
      events.add("waiting for the cluster");
    }
  }

  public enum Mode {
    FIRST_MODE,
    SECOND_MODE
  }

  public static class Section {
    private Duration timeout = Duration.ofSeconds(5);

    public Duration getTimeout() {
      return timeout;
    }

    public void setTimeout(final Duration timeout) {
      this.timeout = timeout;
    }
  }

  /**
   * Properties with a section of the package, a map of sections, and types that are not printed.
   */
  public static class SettingsOfAnyClass {
    private int threads = 2;
    private List<String> names = List.of("a", "b");
    private Mode mode = Mode.FIRST_MODE;
    private Section section = new Section();
    private Map<String, Section> sections = Map.of("first", new Section());
    private Map<String, String> headers = Map.of("Authorization", SECRET);
    private Object blob = new Object();
    private List<Object> objects = List.of();

    public int getThreads() {
      return threads;
    }

    public void setThreads(final int threads) {
      this.threads = threads;
    }

    public List<String> getNames() {
      return names;
    }

    public void setNames(final List<String> names) {
      this.names = names;
    }

    public Mode getMode() {
      return mode;
    }

    public void setMode(final Mode mode) {
      this.mode = mode;
    }

    public Section getSection() {
      return section;
    }

    public void setSection(final Section section) {
      this.section = section;
    }

    public Map<String, Section> getSections() {
      return sections;
    }

    public void setSections(final Map<String, Section> sections) {
      this.sections = sections;
    }

    public Map<String, String> getHeaders() {
      return headers;
    }

    public void setHeaders(final Map<String, String> headers) {
      this.headers = headers;
    }

    public Object getBlob() {
      return blob;
    }

    public void setBlob(final Object blob) {
      this.blob = blob;
    }

    public List<Object> getObjects() {
      return objects;
    }

    public void setObjects(final List<Object> objects) {
      this.objects = objects;
    }
  }
}
