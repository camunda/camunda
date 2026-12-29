/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.exporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.exporter.api.CredentialArguments;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.qa.util.cluster.TestApplication;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneGateway;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.actuate.endpoint.SanitizableData;

@Timeout(4 * 60)
final class CustomExporterCredentialsIT {

  private static final ObjectMapper JSON = new ObjectMapper();
  private static final Map<String, Map<Integer, Map<String, Object>>> OPENED_WITH =
      new ConcurrentHashMap<>();

  private static final List<Integer> PARTITION_IDS = List.of(1, 2);

  @TempDir private Path secrets;

  private final String exporterId = "custom-" + UUID.randomUUID();
  private TestStandaloneBroker broker;

  @AfterEach
  void tearDown() {
    if (broker != null) {
      broker.close();
    }
    OPENED_WITH.remove(exporterId);
  }

  @Test
  void shouldRestartTheExporterWithTheNewValuesOnceTheyAreRotated() throws Exception {
    // given
    final var oldToken = UUID.randomUUID().toString();
    final var newToken = UUID.randomUUID().toString();
    final var oldHost = UUID.randomUUID().toString();
    final var newHost = UUID.randomUUID().toString();
    setSecret("exporter-token", oldToken);
    setSecret("exporter-host", oldHost);
    broker =
        broker(
            Map.of(
                "auth",
                Map.of("token", "secret:exporter-token"),
                "hosts",
                List.of("first-host", "secret:exporter-host")),
            false);
    final var before = startAndReadConfiguration();
    // Spring binds a list in an exporter's arguments as a map of its indices
    awaitOpenedWith(
        Map.of(
            "auth", Map.of("token", oldToken), "hosts", Map.of("0", "first-host", "1", oldHost)));
    assertMasked(before, "/auth/token", oldToken);
    assertMasked(before, "/hosts/1", oldHost);

    // when
    setSecret("exporter-token", newToken);
    setSecret("exporter-host", newHost);

    // then
    awaitOpenedWith(
        Map.of(
            "auth", Map.of("token", newToken), "hosts", Map.of("0", "first-host", "1", newHost)));
    final var after = readConfiguration(broker);
    assertMasked(after, "/auth/token", oldToken, newToken);
    assertMasked(after, "/hosts/1", oldHost, newHost);
  }

  @Test
  void shouldNotReportResolvedValuesOnTheConfigurationPropertiesEndpoint() throws Exception {
    // given
    final var firstHost = UUID.randomUUID().toString();
    setSecret("exporter-bearer", "bearer-" + UUID.randomUUID());
    setSecret("exporter-host", "host-" + UUID.randomUUID());
    broker =
        broker(
            Map.of(
                "auth",
                Map.of("bearer", "secret:exporter-bearer"),
                "hosts",
                List.of(firstHost, "secret:exporter-host")),
            false);

    // when
    final var report = startAndReadConfiguration();

    // then
    assertReported(report, firstHost);
    assertMasked(report, "/auth/bearer", Files.readString(secrets.resolve("exporter-bearer")));
    assertMasked(report, "/hosts/1", Files.readString(secrets.resolve("exporter-host")));
  }

  @Test
  void shouldMaskListedAndDeclaredLiteralCredentials() throws Exception {
    // given
    final var level = UUID.randomUUID().toString();
    final var listed = UUID.randomUUID().toString();
    final var declared = UUID.randomUUID().toString();
    final var args =
        Map.<String, Object>of("auth", Map.of("bearer", listed, "pin", declared), "level", level);
    broker =
        broker(args, false)
            .withDataConfig(
                data ->
                    data.getExporters()
                        .get(exporterId)
                        .setCredentialArguments(List.of("auth.bearer")));

    // when
    final var report = startAndReadConfiguration();

    // then
    awaitOpenedWith(args);
    assertReported(report, level);
    assertMasked(report, "/auth/bearer", listed);
    assertMasked(report, "/auth/pin", declared);
  }

  @Test
  void shouldMaskDeclaredCredentialsOfALegacyOnlyExporter() throws Exception {
    // given
    final var level = UUID.randomUUID().toString();
    final var pin = UUID.randomUUID().toString();
    final var prefix = "zeebe.broker.exporters." + exporterId;
    broker =
        baseBroker(false)
            .withProperty(prefix + ".class-name", TokenExporter.class.getName())
            .withProperty(prefix + ".args.auth.pin", pin)
            .withProperty(prefix + ".args.level", level);

    // when
    final var report = startAndReadConfiguration();

    // then
    awaitOpenedWith(Map.of("auth", Map.of("pin", pin), "level", level));
    assertReported(report, level);
    assertMasked(report, "/auth/pin", pin);
  }

  @Test
  void shouldKeepLegacyArgumentsMaskedWhenATenantLoadsAnExporterWithTheSameId() throws Exception {
    // given
    final var legacyPin = UUID.randomUUID().toString();
    final var legacyLevel = UUID.randomUUID().toString();
    final var tenantPin = UUID.randomUUID().toString();
    final var legacy = "zeebe.broker.exporters." + exporterId;
    final var tenant = "camunda.physical-tenants.default.data.exporters." + exporterId;
    broker =
        baseBroker(false)
            .withProperty(legacy + ".class-name", TokenExporter.class.getName())
            .withProperty(legacy + ".args.auth.pin", legacyPin)
            .withProperty(legacy + ".args.level", legacyLevel)
            .withProperty("camunda.physical-tenants.default.data.exporters-assigned[0]", exporterId)
            .withProperty(tenant + ".class-name", TokenExporter.class.getName())
            .withProperty(tenant + ".args.auth.pin", tenantPin);

    // when
    final var report = startAndReadConfiguration();

    // then
    awaitOpenedWith(Map.of("auth", Map.of("pin", tenantPin)));
    assertMasked(report, "/auth/pin", legacyPin, tenantPin);
    assertMasked(report, "/level", legacyLevel);
  }

  @Test
  void shouldMaskBothRootAndOverridingTenantCredentials() throws Exception {
    // given
    final var rootLevel = UUID.randomUUID().toString();
    final var rootPin = UUID.randomUUID().toString();
    final var tenantPin = UUID.randomUUID().toString();
    broker =
        broker(Map.of("auth", Map.of("pin", rootPin), "level", rootLevel), false)
            .withProperty("camunda.physical-tenants.default.data.exporters-assigned[0]", exporterId)
            .withProperty(
                "camunda.physical-tenants.default.data.exporters." + exporterId + ".args.auth.pin",
                tenantPin);

    // when
    final var report = startAndReadConfiguration();

    // then
    awaitOpenedWith(Map.of("auth", Map.of("pin", tenantPin)));
    assertReported(report, rootLevel);
    assertMasked(report, "/auth/pin", rootPin, tenantPin);
  }

  @Test
  void shouldMaskAllCustomExporterArgumentsOnAStandaloneGateway() throws Exception {
    // given
    final var pin = UUID.randomUUID().toString();
    final var level = UUID.randomUUID().toString();
    final var index = UUID.randomUUID().toString();
    try (final var gateway = new TestStandaloneGateway()) {
      gateway
          .withUnauthenticatedAccess()
          .withUnifiedConfig(
              camunda -> {
                final var exporters = camunda.getData().getExporters();
                final var custom = new io.camunda.configuration.data.Exporter();
                custom.setClassName(TokenExporter.class.getName());
                custom.setArgs(Map.of("auth", Map.of("pin", pin), "levels", List.of(level)));
                exporters.put(exporterId, custom);
                final var builtin = new io.camunda.configuration.data.Exporter();
                builtin.setClassName("io.camunda.zeebe.exporter.ElasticsearchExporter");
                builtin.setArgs(Map.of("index", Map.of("prefix", index)));
                exporters.put("builtin", builtin);
              })
          .withProperty("management.endpoint.configprops.access", "unrestricted")
          .withProperty("management.endpoint.configprops.show-values", "always")
          .start();

      // when
      final var report = readConfiguration(gateway);

      // then
      assertReported(report, index);
      assertMasked(report, "/auth/pin", pin);
      assertMasked(report, "/levels/0", level);
    }
  }

  @Test
  void shouldMaskAllArgumentsWhenNoTenantLoadsTheCustomExporter() throws Exception {
    // given
    final var pin = UUID.randomUUID().toString();
    final var level = UUID.randomUUID().toString();
    broker =
        broker(Map.of("auth", Map.of("pin", pin), "level", level), false)
            .withProperty("camunda.physical-tenants.default.data.exporters-assigned", "");

    // when
    final var report = startAndReadConfiguration();

    // then
    assertMasked(report, "/auth/pin", pin);
    assertMasked(report, "/level", level);
  }

  @Test
  void shouldNotStartWithALiteralTokenWhenLiteralCredentialsAreRejected() {
    // given
    broker = broker(Map.of("auth", Map.of("token", "literal-token")), true);

    // when / then
    assertThatThrownBy(broker::start)
        .rootCause()
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.exporters.%s.args.auth.token".formatted(exporterId))
        .hasMessageNotContaining("literal-token");
  }

  private String startAndReadConfiguration() throws Exception {
    broker
        .withProperty("management.endpoint.configprops.access", "unrestricted")
        .withProperty("management.endpoint.configprops.show-values", "always")
        .start()
        .awaitCompleteTopology(1, PARTITION_IDS.size(), 1, Duration.ofMinutes(1));

    return readConfiguration(broker);
  }

  private String readConfiguration(final TestApplication<?> node) throws Exception {
    try (final var client = HttpClient.newHttpClient()) {
      final var response =
          client.send(
              HttpRequest.newBuilder(node.actuatorUri("configprops")).GET().build(),
              BodyHandlers.ofString());
      assertThat(response.statusCode()).isEqualTo(200);
      assertReported(response.body(), exporterId);
      return response.body();
    }
  }

  private static void assertReported(final String report, final String value) {
    assertThat(report.contains(value)).as("Expected configprops to include %s", value).isTrue();
  }

  private void assertMasked(final String report, final String argument, final String... values)
      throws IOException {
    final var reported =
        JSON.readTree(report).path("contexts").findValues("properties").stream()
            .flatMap(properties -> properties.findValues("exporters").stream())
            .map(exporters -> exporters.path(exporterId).path("args").at(argument))
            .filter(node -> !node.isMissingNode())
            .toList();
    assertThat(reported).as("Expected configprops to include argument %s", argument).isNotEmpty();
    assertThat(
            reported.stream()
                .allMatch(node -> SanitizableData.SANITIZED_VALUE.equals(node.asText())))
        .as("Expected configprops to mask argument %s", argument)
        .isTrue();
    for (final var value : values) {
      assertThat(report.contains(value))
          .as("Expected configprops to omit the value of %s", argument)
          .isFalse();
    }
  }

  private void setSecret(final String name, final String value) throws IOException {
    Files.writeString(secrets.resolve(name), value, StandardCharsets.UTF_8);
  }

  private void awaitOpenedWith(final Map<String, Object> arguments) {
    Awaitility.await("until the exporter opens with the expected arguments on every partition")
        .atMost(Duration.ofMinutes(2))
        .untilAsserted(
            () ->
                assertThat(OPENED_WITH.getOrDefault(exporterId, Map.of()))
                    .withFailMessage("Expected exporter %s to open on all partitions", exporterId)
                    .containsOnlyKeys(PARTITION_IDS)
                    .withFailMessage("Unexpected arguments for exporter %s", exporterId)
                    .allSatisfy((partitionId, opened) -> assertThat(opened).isEqualTo(arguments)));
  }

  private TestStandaloneBroker broker(
      final Map<String, Object> arguments, final boolean rejectLiterals) {
    return baseBroker(rejectLiterals)
        .withExporter(
            exporterId,
            config -> {
              config.setClassName(TokenExporter.class.getName());
              config.setArgs(arguments);
            });
  }

  private TestStandaloneBroker baseBroker(final boolean rejectLiterals) {
    final var store = new FileStore();
    store.setPath(secrets.toString());
    return new TestStandaloneBroker()
        .withUnauthenticatedAccess()
        .withUnifiedConfig(camunda -> camunda.getCluster().setPartitionCount(PARTITION_IDS.size()))
        .withSecondaryStorageType(SecondaryStorageType.none)
        .withUnifiedConfig(
            camunda -> {
              camunda.getSecrets().getInternalConfig().setFile(store);
              camunda.getSecrets().setRefreshInterval(Duration.ofSeconds(30));
              camunda.getSecrets().setRejectLiteralCredentials(rejectLiterals);
              camunda.getSecurity().getInitialization().setUsers(List.of());
            });
  }

  /** Captures the latest arguments per exporter and partition on open. */
  @CredentialArguments({"auth.token", "auth.pin"})
  public static final class TokenExporter implements Exporter {

    private Context context;

    @Override
    public void configure(final Context context) {
      this.context = context;
    }

    @Override
    public void open(final Controller controller) {
      OPENED_WITH
          .computeIfAbsent(context.getConfiguration().getId(), id -> new ConcurrentHashMap<>())
          .put(context.getPartitionId(), context.getConfiguration().getArguments());
    }

    @Override
    public void export(final Record<?> record) {}
  }
}
