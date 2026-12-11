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

import io.camunda.configuration.Secrets.FileStore;
import io.camunda.configuration.UnifiedConfigurationException;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.exporter.api.CredentialArguments;
import io.camunda.zeebe.exporter.api.Exporter;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import java.io.IOException;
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

/**
 * Refers to configuration secrets in the arguments of an exporter that doesn't come with Camunda.
 */
@Timeout(4 * 60)
final class CustomExporterCredentialsIT {

  // the arguments each exporter was last opened with, on each partition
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
    setSecret("exporter-token", "old-token");
    setSecret("exporter-host", "old-host");
    broker =
        broker(
                Map.of(
                    "auth",
                    Map.of("token", "secret:exporter-token"),
                    "hosts",
                    List.of("first-host", "secret:exporter-host")),
                false)
            .start()
            .awaitCompleteTopology(1, PARTITION_IDS.size(), 1, Duration.ofMinutes(1));
    // Spring binds a list in an exporter's arguments as a map of its indices
    awaitOpenedWith(
        Map.of(
            "auth",
            Map.of("token", "old-token"),
            "hosts",
            Map.of("0", "first-host", "1", "old-host")));

    // when
    setSecret("exporter-token", "new-token");
    setSecret("exporter-host", "new-host");

    // then
    awaitOpenedWith(
        Map.of(
            "auth",
            Map.of("token", "new-token"),
            "hosts",
            Map.of("0", "first-host", "1", "new-host")));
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

  private void setSecret(final String name, final String value) throws IOException {
    Files.writeString(secrets.resolve(name), value, StandardCharsets.UTF_8);
  }

  private void awaitOpenedWith(final Map<String, Object> arguments) {
    Awaitility.await("until the exporter is opened with " + arguments + " on every partition")
        .atMost(Duration.ofMinutes(2))
        .untilAsserted(
            () ->
                assertThat(OPENED_WITH.getOrDefault(exporterId, Map.of()))
                    .containsOnlyKeys(PARTITION_IDS)
                    .allSatisfy((partitionId, opened) -> assertThat(opened).isEqualTo(arguments)));
  }

  private TestStandaloneBroker broker(
      final Map<String, Object> arguments, final boolean rejectLiterals) {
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
            })
        .withExporter(
            exporterId,
            config -> {
              config.setClassName(TokenExporter.class.getName());
              config.setArgs(arguments);
            });
  }

  /** Records the arguments it's opened with, which only a partition does. */
  @CredentialArguments("auth.token")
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
