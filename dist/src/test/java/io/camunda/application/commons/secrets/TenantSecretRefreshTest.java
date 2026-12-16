/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.secrets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.application.commons.secrets.ConfigurationSecretRefreshReport.Failure;
import io.camunda.application.commons.secrets.ConfigurationSecretRefreshReport.Reason;
import io.camunda.application.commons.secrets.TenantSecretRefresh.Source;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.ConfigurationSecretReference;
import io.camunda.secretstore.SecretErrorCode;
import io.camunda.secretstore.SecretResolutionResult;
import io.camunda.secretstore.SecretResolutionResult.Failed;
import io.camunda.secretstore.SecretResolutionResult.Resolved;
import io.camunda.secretstore.SecretStore;
import io.camunda.secretstore.SecretStoreUnavailableException;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.camunda.zeebe.test.util.logging.LogCapturer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.apache.logging.log4j.Level;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class TenantSecretRefreshTest {

  private static final Duration INTERVAL = Duration.ofMinutes(5);
  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";
  private static final String USERNAME = "data.secondary-storage.elasticsearch.username";
  private static final String LICENSE = "license.key";
  private static final String OPENSEARCH_PASSWORD = "data.secondary-storage.opensearch.password";

  private final FakeStore store = new FakeStore();
  private final FakeClient client = new FakeClient(Set.of(PASSWORD, USERNAME), Set.of());
  private final RefreshableClients clients = new RefreshableClients();
  private final AutoCloseable registration = clients.register("tenanta", client);
  private final Camunda configuration = configuration("old-password", "camunda");
  private final AtomicReference<Instant> now = new AtomicReference<>(Instant.ofEpochSecond(1_000));
  private final SimpleMeterRegistry meterRegistry = new SimpleMeterRegistry();
  private final ConfigurationSecretRefreshReport report =
      new ConfigurationSecretRefreshReport(
          meterRegistry, InstantSource.fixed(Instant.ofEpochSecond(1_000)));

  @Test
  void shouldPassAChangedValueToTheClientThatUsesIt() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).containsExactly(Map.of(PASSWORD, "new-password"));
  }

  @Test
  void shouldRunAgainAfterTheIntervalWhenEveryReadSucceeds() {
    // given
    final var refresh = refresh();

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(INTERVAL);
  }

  @Test
  void shouldPassOnlyTheValuesThatReferToASecret() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes.getFirst()).doesNotContainKey(USERNAME);
  }

  @Test
  void shouldPassAChangedValueReadFromTheRootConfigurationToTheClientThatUsesIt() {
    // given
    final var defaultStore = new FakeStore();
    defaultStore.values.put("license", new Resolved("old-license"));
    final var licensed = new FakeClient(Set.of(LICENSE), Set.of());
    clients.register("tenanta", licensed);
    final var refresh =
        new TenantSecretRefresh(
            "tenanta",
            INTERVAL,
            List.of(
                new Source("its configuration secrets store", () -> Optional.of(store), Map.of()),
                new Source(
                    "the configuration secrets store of physical tenant 'default'",
                    () -> Optional.of(defaultStore),
                    Map.of(LICENSE, new ConfigurationSecretReference("license")))),
            licensed("old-license"),
            () -> clients.forPhysicalTenant("tenanta"),
            report);
    defaultStore.values.put("license", new Resolved("new-license"));

    // when
    refresh.run(now.get());

    // then
    assertThat(licensed.refreshes).containsExactly(Map.of(LICENSE, "new-license"));
  }

  @Test
  void shouldNotRefreshAClientWhoseValuesDidntChange() {
    // given
    final var refresh = refresh();

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).isEmpty();
  }

  @Test
  void shouldKeepTheCurrentValueWhenAReadFails() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Failed(SecretErrorCode.NOT_FOUND, "missing", null));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).isEmpty();
  }

  @Test
  void shouldBackOffWhenAReadFails() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Failed(SecretErrorCode.NOT_FOUND, "missing", null));

    // when
    final var first = refresh.run(now.get());
    final var second = refresh.run(now.get());

    // then
    assertThat(first).isEqualTo(Duration.ofSeconds(10));
    assertThat(second).isEqualTo(Duration.ofSeconds(20));
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\n"})
  void shouldKeepTheCurrentValueWhenTheStoreReturnsABlankValue(final String blank) {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved(blank));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"", " ", "\n"})
  void shouldBackOffWhenTheStoreReturnsABlankValue(final String blank) {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved(blank));

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  void shouldBackOffWhenTheStoreFailsUnexpectedly() {
    // given
    final var refresh = refresh();
    store.unexpected = true;

    // when
    final var first = refresh.run(now.get());
    final var second = refresh.run(now.get());

    // then
    assertThat(first).isEqualTo(Duration.ofSeconds(10));
    assertThat(second).isEqualTo(Duration.ofSeconds(20));
  }

  @Test
  void shouldBackOffWhenTheStoreThrowsAnError() {
    // given
    final var refresh = refresh();
    store.error = new NoClassDefFoundError("missing SDK class");

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  void shouldBackOffNoLongerThanTheInterval() {
    // given
    final var refresh = refresh();
    store.unavailable = true;
    for (var i = 0; i < 10; i++) {
      refresh.run(now.get());
    }

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(INTERVAL);
  }

  @Test
  void shouldBackOffFromTheStartAgainOnceAReadSucceeds() {
    // given
    final var refresh = refresh();
    store.unavailable = true;
    refresh.run(now.get());
    refresh.run(now.get());
    store.unavailable = false;
    refresh.run(now.get());
    store.unavailable = true;

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  void shouldTryAgainAfterTheIntervalWhenAClientFailsToTakeTheNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;

    // when
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());

    // then
    assertThat(client.refreshes)
        .hasSize(2)
        .allSatisfy(values -> assertThat(values).containsEntry(PASSWORD, "new-password"));
  }

  @Test
  void shouldTryAgainAfterTheIntervalWhenAClientIsSlowToRejectTheNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    client.onRefresh = () -> waitFor(Duration.ofSeconds(30));

    // when
    refresh.run(now.get());
    waitFor(INTERVAL.minusSeconds(30));
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(2);
  }

  @Test
  void shouldRunAgainWhenARetryIsDueBeforeTheNextRun() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    refresh.run(now.get());
    waitFor(INTERVAL.minusMillis(1));

    // when
    final var next = refresh.run(now.get());
    waitFor(next);
    refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofMillis(1));
    assertThat(client.refreshes).hasSize(2);
  }

  @Test
  void shouldRunAgainWhenARetryIsDueBeforeTheBackoffEnds() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    refresh.run(now.get());
    waitFor(INTERVAL.minusSeconds(5));
    store.unavailable = true;

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofSeconds(5));
  }

  @Test
  void shouldNotPutOffTheNextRunForALaterRetry() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    refresh.run(now.get());
    store.unavailable = true;

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(Duration.ofSeconds(10));
  }

  @Test
  void shouldNotRunAgainAtOnceForARetryThatIsOverdue() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    refresh.run(now.get());
    waitFor(INTERVAL.multipliedBy(2));
    client.filesFailure = new IllegalStateException("closed");

    // when
    final var next = refresh.run(now.get());

    // then
    assertThat(next).isEqualTo(INTERVAL);
  }

  @Test
  void shouldBackOffTryingValuesThatAClientKeepsRejecting() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = Integer.MAX_VALUE;

    // when
    for (var i = 0; i < 8; i++) {
      refresh.run(now.get());
      waitFor(INTERVAL);
    }

    // then
    assertThat(client.refreshes).hasSize(4);
  }

  @Test
  void shouldNotBackOffLongerThanAnHour() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = Integer.MAX_VALUE;
    for (var i = 0; i < 10; i++) {
      refresh.run(now.get());
      waitFor(Duration.ofHours(1));
    }
    final var attempts = client.refreshes.size();

    // when
    waitFor(Duration.ofMinutes(-1));
    refresh.run(now.get());
    final var early = client.refreshes.size();
    waitFor(Duration.ofMinutes(1));
    refresh.run(now.get());

    // then
    assertThat(early).isEqualTo(attempts);
    assertThat(client.refreshes).hasSize(attempts + 1);
  }

  @Test
  void shouldReconcileAReversionAfterAPartiallyAppliedRefresh() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 2;
    refresh.run(now.get());

    // when
    store.values.put("es-password", new Resolved("old-password"));
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());

    // then
    assertThat(client.refreshes)
        .extracting(values -> values.get(PASSWORD))
        .containsExactly("new-password", "old-password", "old-password");
  }

  @Test
  void shouldTryAChangedValueAtTheNextRunWithoutWaitingForTheBackoff() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("rejected-password"));
    client.failures = Integer.MAX_VALUE;
    for (var i = 0; i < 2; i++) {
      refresh.run(now.get());
      waitFor(INTERVAL);
    }
    final var attempts = client.refreshes.size();
    client.failures = 0;
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(attempts + 1);
    assertThat(client.refreshes.getLast()).containsEntry(PASSWORD, "new-password");
  }

  @Test
  void shouldPassAUsernameAndPasswordTogetherOnceBothHaveChanged() {
    // given
    store.values.put("es-username", new Resolved("old-user"));
    store.values.put("es-password", new Resolved("old-password"));
    final var refresh =
        new TenantSecretRefresh(
            "tenanta",
            INTERVAL,
            List.of(
                new Source(
                    "its configuration secrets store",
                    () -> Optional.of(store),
                    Map.of(
                        USERNAME, new ConfigurationSecretReference("es-username"),
                        PASSWORD, new ConfigurationSecretReference("es-password")))),
            configuration("old-password", "old-user"),
            () -> clients.forPhysicalTenant("tenanta"),
            report);
    store.values.put("es-username", new Resolved("new-user"));
    client.failures = 1;
    refresh.run(now.get());
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes)
        .containsExactly(
            Map.of(USERNAME, "new-user", PASSWORD, "old-password"),
            Map.of(USERNAME, "new-user", PASSWORD, "new-password"));
  }

  @Test
  void shouldStartBackingOffAgainAfterAClientTakesNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("rejected-password"));
    client.failures = Integer.MAX_VALUE;
    for (var i = 0; i < 3; i++) {
      refresh.run(now.get());
      waitFor(INTERVAL);
    }
    client.failures = 0;
    store.values.put("es-password", new Resolved("accepted-password"));
    refresh.run(now.get());
    client.failures = Integer.MAX_VALUE;
    store.values.put("es-password", new Resolved("another-password"));
    final var attempts = client.refreshes.size();

    // when
    waitFor(INTERVAL);
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(attempts + 2);
  }

  @Test
  void shouldRefreshTheOtherClientsWhenOneFailsUnexpectedly() {
    // given
    final var failing = new FakeClient(Set.of(PASSWORD), Set.of());
    failing.unexpected = true;
    clients.register("tenanta", failing);
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(1);
  }

  @Test
  void shouldRefreshTheOtherClientsWhenOneThrowsAnError() {
    // given
    final var failing = new FakeClient(Set.of(PASSWORD), Set.of());
    failing.error = new LinkageError("missing driver");
    clients.register("tenanta", failing);
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(1);
  }

  @Test
  void shouldStopRefreshingClientsOnceInterrupted() {
    // given
    final var other = new FakeClient(Set.of(PASSWORD), Set.of());
    client.interrupts = true;
    other.interrupts = true;
    clients.register("tenanta", other);
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    try {
      // when
      refresh.run(now.get());

      // then
      assertThat(client.refreshes.size() + other.refreshes.size()).isOne();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldLogAnAppliedChangeByItsReferenceAndProperty() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.INFO)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.INFO))
          .anySatisfy(
              message ->
                  assertThat(message)
                      .contains("applied a change of [secret:es-password for " + PASSWORD + "]"));
    }
  }

  @Test
  void shouldLogAFailedReadByItsReferenceAndProperty() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Failed(SecretErrorCode.NOT_FOUND, "missing", null));

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.WARN)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .anySatisfy(
              message ->
                  assertThat(message)
                      .contains(
                          "failed to read secret:es-password for [" + PASSWORD + "]", "NOT_FOUND"));
    }
  }

  @Test
  void shouldLogAChangeThatNoClientTakesForEachPropertyThatNoClientTakes() {
    // given
    final var refresh = refreshWithAPropertyThatNoClientTakes();
    store.values.put("es-password", new Resolved("new-password"));

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.INFO)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.INFO))
          .filteredOn(message -> message.contains("no client takes"))
          .singleElement()
          .asString()
          .contains(OPENSEARCH_PASSWORD);
    }
  }

  @ParameterizedTest
  @EnumSource(Scenario.class)
  void shouldNeverLogAValue(final Scenario scenario) {
    // given
    final var refresh = refreshWithAPropertyThatNoClientTakes();
    store.values.put("es-password", new Resolved("new-password"));
    switch (scenario) {
      case REJECTED -> client.failures = 1;
      case CLIENT_FAILED -> client.unexpected = true;
      case READ_FAILED ->
          store.values.put(
              "es-password", new Failed(SecretErrorCode.ACCESS_DENIED, "denied", null));
      case BLANK -> store.values.put("es-password", new Resolved(" "));
      case STORE_UNAVAILABLE -> store.unavailable = true;
      case STORE_FAILED -> store.unexpected = true;
      default -> {}
    }

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.DEBUG)) {
      // when
      refresh.run(now.get());
      waitFor(INTERVAL);
      refresh.run(now.get());

      // then
      assertThat(logs.containsInMessagesOrThrowables("old-password")).isFalse();
      assertThat(logs.containsInMessagesOrThrowables("new-password")).isFalse();
    }
  }

  @Test
  void shouldTreatAClientRegisteredAgainAsNew() throws Exception {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    refresh.run(now.get());
    registration.close();
    refresh.run(now.get());

    // when
    clients.register("tenanta", client);
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(2);
  }

  @Test
  void shouldNotLogAFailureOfAClientThatUnregisteredWhileItWasRefreshed() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.onRefresh = registration;
    client.failures = 1;

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.WARN)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .noneMatch(message -> message.contains("its fake client"));
    }
  }

  @Test
  void shouldRefreshAClientWhenAFileItReadsIsReplaced(@TempDir final Path directory)
      throws IOException {
    // given
    final var keyStore = Files.writeString(directory.resolve("keystore.p12"), "old");
    final var fileClient = new FakeClient(Set.of(USERNAME), Set.of(keyStore));
    clients.register("tenanta", fileClient);
    final var refresh = refresh();
    refresh.run(now.get());

    // when
    Files.writeString(keyStore, "new");
    refresh.run(now.get());

    // then
    assertThat(fileClient.refreshes).containsExactly(Map.of());
  }

  @Test
  void shouldRefreshAClientWhenAFileItReadsIsReplacedBeforeTheFirstRun(
      @TempDir final Path directory) throws IOException {
    // given
    final var keyStore = Files.writeString(directory.resolve("keystore.p12"), "old");
    final var fileClient = new FakeClient(Set.of(USERNAME), Set.of(keyStore));
    clients.register("tenanta", fileClient);
    final var refresh = refresh();

    // when
    Files.writeString(keyStore, "new");
    refresh.run(now.get());

    // then
    assertThat(fileClient.refreshes).containsExactly(Map.of());
  }

  @Test
  void shouldReportAReferenceThatCantBeReadForEachClientThatUsesIt() {
    // given
    final var other = new FakeClient(Set.of(PASSWORD), Set.of());
    other.name = "other";
    clients.register("tenanta", other);
    final var refresh = refresh();
    store.values.put("es-password", new Failed(SecretErrorCode.NOT_FOUND, "missing", null));

    // when
    refresh.run(now.get());

    // then
    assertThat(
            meterRegistry
                .get(ConfigurationSecretRefreshMetricsDoc.FAILING.getName())
                .tag("physicalTenant", "tenanta")
                .tag("reference", "secret:es-password")
                .tag("reason", "not_found")
                .gauges())
        .extracting(gauge -> gauge.getId().getTag("client"), gauge -> gauge.value())
        .containsExactlyInAnyOrder(tuple("fake", 1.0), tuple("other", 1.0));
  }

  @ParameterizedTest
  @CsvSource({
    "NOT_FOUND, NOT_FOUND",
    "ACCESS_DENIED, ACCESS_DENIED",
    "INVALID_REF, UNREADABLE",
    "UNREADABLE, UNREADABLE"
  })
  void shouldReportWhyAReferenceCantBeRead(final SecretErrorCode code, final Reason reason) {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Failed(code, "failed", null));

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", reason));
  }

  @Test
  void shouldReportAReferenceTheStoreReturnsNoValueFor() {
    // given
    final var refresh = refresh();
    store.values.remove("es-password");

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.UNREADABLE));
  }

  @Test
  void shouldReportTheReferencesOfAStoreThatIsntAvailable() {
    // given
    final var refresh =
        new TenantSecretRefresh(
            "tenanta",
            INTERVAL,
            List.of(
                new Source(
                    "its configuration secrets store",
                    Optional::empty,
                    Map.of(PASSWORD, new ConfigurationSecretReference("es-password")))),
            configuration,
            () -> clients.forPhysicalTenant("tenanta"),
            report);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.STORE_UNREACHABLE));
  }

  @Test
  void shouldListAReferenceThatCantBeReadInTheHealthDetails() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Failed(SecretErrorCode.NOT_FOUND, "missing", null));

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing())
        .containsExactly(
            Map.entry(
                "tenanta", Set.of(new Failure("secret:es-password", "fake", Reason.NOT_FOUND))));
  }

  @Test
  void shouldReportABlankValue() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved(" "));

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.BLANK));
  }

  @Test
  void shouldReportAFileAClientReadsThatCantBeRead(@TempDir final Path directory)
      throws IOException {
    // given
    final var keyStore = Files.writeString(directory.resolve("keystore.p12"), "old");
    clients.register("tenanta", new FakeClient(Set.of(USERNAME), Set.of(keyStore)));
    final var refresh = refresh();
    Files.delete(keyStore);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure(keyStore.toString(), "fake", Reason.UNREADABLE));
  }

  @Test
  void shouldReportOnlyTheClientsOfAStoreThatCantBeRead() {
    // given
    final var defaultStore = new FakeStore();
    defaultStore.values.put("license", new Resolved("old-license"));
    defaultStore.unavailable = true;
    final var licensed = new FakeClient(Set.of(LICENSE), Set.of());
    licensed.name = "licensed";
    clients.register("tenanta", licensed);
    store.values.put("es-password", new Resolved("old-password"));
    configuration.getLicense().setKey("old-license");
    final var refresh =
        new TenantSecretRefresh(
            "tenanta",
            INTERVAL,
            List.of(
                new Source(
                    "its configuration secrets store",
                    () -> Optional.of(store),
                    Map.of(PASSWORD, new ConfigurationSecretReference("es-password"))),
                new Source(
                    "the configuration secrets store of physical tenant 'default'",
                    () -> Optional.of(defaultStore),
                    Map.of(LICENSE, new ConfigurationSecretReference("license")))),
            configuration,
            () -> clients.forPhysicalTenant("tenanta"),
            report);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:license", "licensed", Reason.STORE_UNREACHABLE));
  }

  @Test
  void shouldClearAFailureOnceTheReferenceCanBeReadAgain() {
    // given
    final var refresh = refresh();
    store.unavailable = true;
    refresh.run(now.get());

    // when
    store.unavailable = false;
    refresh.run(now.get());

    // then
    assertThat(meterRegistry.find(ConfigurationSecretRefreshMetricsDoc.FAILING.getName()).gauges())
        .isEmpty();
  }

  @Test
  void shouldReportAReferenceThatNoClientTakesWhenItCantBeRead() throws Exception {
    // given
    registration.close();
    final var refresh = refresh();
    store.unavailable = true;

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(
            new Failure(
                "secret:es-password", TenantSecretRefresh.STARTUP, Reason.STORE_UNREACHABLE));
  }

  @Test
  void shouldReportAClientThatRejectsTheNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.REJECTED_BY_CHECK));
  }

  @Test
  void shouldReportAClientWhoseNewCredentialsAreRejected() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    client.failure = ClientCheckException.authenticationFailed("rejected", null);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldReportAClientThatCantReachItsService() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    client.failure = ClientCheckException.unreachable("unreachable", null);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.SERVICE_UNREACHABLE));
  }

  @Test
  void shouldLogWhyAClientRejectedTheNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = 1;
    client.failure = ClientCheckException.authenticationFailed("rejected", null);

    // when
    try (final var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.WARN)) {
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.WARN))
          .anySatisfy(
              warning ->
                  assertThat(warning)
                      .contains("its fake client (the service rejected the new credentials)"));
    }
  }

  @Test
  void shouldKeepReportingARejectedValueWhileBackingOff() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = Integer.MAX_VALUE;
    refresh.run(now.get());
    waitFor(INTERVAL);
    refresh.run(now.get());

    // when
    waitFor(INTERVAL);
    refresh.run(now.get());

    // then
    assertThat(client.refreshes).hasSize(2);
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.REJECTED_BY_CHECK));
  }

  @Test
  void shouldReportWhyAClientLastRejectedTheNewValues() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.failures = Integer.MAX_VALUE;
    client.failure = ClientCheckException.unreachable("unreachable", null);
    refresh.run(now.get());
    waitFor(INTERVAL);
    client.failure = ClientCheckException.authenticationFailed("rejected", null);

    // when
    refresh.run(now.get());

    // then
    assertThat(report.failing().get("tenanta"))
        .containsExactly(new Failure("secret:es-password", "fake", Reason.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldRecordWhenAChangeWasApplied() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));

    // when
    refresh.run(now.get());

    // then
    assertThat(
            meterRegistry
                .get(ConfigurationSecretRefreshMetricsDoc.LAST_APPLIED.getName())
                .tag("physicalTenant", "tenanta")
                .tag("reference", "secret:es-password")
                .gauge()
                .value())
        .isEqualTo(1_000);
  }

  @Test
  void shouldBackOffWhenAFileAClientReadsCantBeRead(@TempDir final Path directory)
      throws IOException {
    // given
    final var keyStore = Files.writeString(directory.resolve("keystore.p12"), "old");
    final var fileClient = new FakeClient(Set.of(USERNAME), Set.of(keyStore));
    clients.register("tenanta", fileClient);
    final var refresh = refresh();
    Files.delete(keyStore);

    // when
    final var first = refresh.run(now.get());
    final var second = refresh.run(now.get());

    // then
    assertThat(first).isEqualTo(Duration.ofSeconds(10));
    assertThat(second).isEqualTo(Duration.ofSeconds(20));
    assertThat(fileClient.refreshes).isEmpty();
  }

  @Test
  void shouldNotLogAChangeThatAClientTookAsOneNoClientTakesOnceTheClientUnregisters()
      throws Exception {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    refresh.run(now.get());
    registration.close();

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.INFO)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.INFO))
          .noneMatch(message -> message.contains("no client takes"));
    }
  }

  @Test
  void shouldNotLogAChangeAsOneNoClientTakesWhenTheClientThatTakesItFailsUnexpectedly() {
    // given
    final var refresh = refresh();
    store.values.put("es-password", new Resolved("new-password"));
    client.filesFailure = new IllegalStateException("closed");

    try (var logs = LogCapturer.capturing(TenantSecretRefresh.class, Level.INFO)) {
      // when
      refresh.run(now.get());

      // then
      assertThat(logs.messagesAt(Level.INFO))
          .noneMatch(message -> message.contains("no client takes"));
    }
  }

  private TenantSecretRefresh refresh() {
    store.values.putIfAbsent("es-password", new Resolved("old-password"));
    return new TenantSecretRefresh(
        "tenanta",
        INTERVAL,
        List.of(
            new Source(
                "its configuration secrets store",
                () -> Optional.of(store),
                Map.of(PASSWORD, new ConfigurationSecretReference("es-password")))),
        configuration,
        () -> clients.forPhysicalTenant("tenanta"),
        report);
  }

  private TenantSecretRefresh refreshWithAPropertyThatNoClientTakes() {
    store.values.put("es-password", new Resolved("old-password"));
    return new TenantSecretRefresh(
        "tenanta",
        INTERVAL,
        List.of(
            new Source(
                "its configuration secrets store",
                () -> Optional.of(store),
                Map.of(
                    PASSWORD, new ConfigurationSecretReference("es-password"),
                    OPENSEARCH_PASSWORD, new ConfigurationSecretReference("es-password")))),
        withOpensearchPassword(configuration, "old-password"),
        () -> clients.forPhysicalTenant("tenanta"),
        report);
  }

  private static Camunda configuration(final String password, final String username) {
    final var camunda = new Camunda();
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setPassword(password);
    elasticsearch.setUsername(username);
    return camunda;
  }

  private static Camunda licensed(final String key) {
    final var camunda = new Camunda();
    camunda.getLicense().setKey(key);
    return camunda;
  }

  private static Camunda withOpensearchPassword(final Camunda camunda, final String password) {
    camunda.getData().getSecondaryStorage().getOpensearch().setPassword(password);
    return camunda;
  }

  private static String elasticsearchPassword(final Camunda camunda) {
    return camunda.getData().getSecondaryStorage().getElasticsearch().getPassword();
  }

  private void waitFor(final Duration duration) {
    now.updateAndGet(instant -> instant.plus(duration));
  }

  enum Scenario {
    APPLIED,
    REJECTED,
    CLIENT_FAILED,
    READ_FAILED,
    BLANK,
    STORE_UNAVAILABLE,
    STORE_FAILED
  }

  private static final class FakeStore implements SecretStore {

    private final Map<String, SecretResolutionResult> values = new HashMap<>();
    private boolean unavailable;
    private boolean unexpected;
    private @Nullable Error error;

    @Override
    public Map<String, SecretResolutionResult> resolve(final Set<String> names) {
      if (error != null) {
        throw error;
      }
      if (unavailable) {
        throw new SecretStoreUnavailableException("unreachable");
      }
      if (unexpected) {
        throw new IllegalStateException("closed");
      }
      final Map<String, SecretResolutionResult> results = new HashMap<>();
      names.forEach(name -> results.put(name, values.get(name)));
      return results;
    }

    @Override
    public List<String> list() {
      return List.copyOf(values.keySet());
    }
  }

  private static final class FakeClient implements RefreshableClient {

    private final Set<String> properties;
    private final Set<Path> files;
    private final List<Map<String, String>> refreshes = new ArrayList<>();
    private String name = "fake";
    private int failures;
    private Exception failure = new IllegalStateException("rejected");
    private boolean unexpected;
    private boolean interrupts;
    private @Nullable Error error;
    private @Nullable AutoCloseable onRefresh;
    private @Nullable RuntimeException filesFailure;

    private FakeClient(final Set<String> properties, final Set<Path> files) {
      this.properties = properties;
      this.files = files;
    }

    @Override
    public String name() {
      return name;
    }

    @Override
    public Set<String> properties() {
      return properties;
    }

    @Override
    public Set<Path> files() {
      if (filesFailure != null) {
        throw filesFailure;
      }
      return files;
    }

    @Override
    public void refresh(final Map<String, String> values) {
      refreshes.add(values);
      if (onRefresh != null) {
        try {
          onRefresh.close();
        } catch (final Exception e) {
          throw new IllegalStateException(e);
        }
      }
      if (error != null) {
        throw error;
      }
      if (interrupts) {
        Thread.currentThread().interrupt();
        throw new ClientRefreshException("interrupted", null);
      }
      if (unexpected) {
        throw new IllegalStateException("unexpected");
      }
      if (failures > 0) {
        failures--;
        throw new ClientRefreshException("rejected", failure);
      }
    }
  }
}
