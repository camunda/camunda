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

  private static final Map<String, Map<String, Object>> CONFIGURED_ARGUMENTS =
      new ConcurrentHashMap<>();

  @TempDir private Path secrets;

  private final String exporterId = "custom-" + UUID.randomUUID();
  private TestStandaloneBroker broker;

  @AfterEach
  void tearDown() {
    if (broker != null) {
      broker.close();
    }
    CONFIGURED_ARGUMENTS.remove(exporterId);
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
            .awaitCompleteTopology();
    // Spring binds a list in an exporter's arguments as a map of its indices
    awaitConfigured(
        Map.of(
            "auth",
            Map.of("token", "old-token"),
            "hosts",
            Map.of("0", "first-host", "1", "old-host")));

    // when
    setSecret("exporter-token", "new-token");
    setSecret("exporter-host", "new-host");

    // then
    awaitConfigured(
        Map.of(
            "auth",
            Map.of("token", "new-token"),
            "hosts",
            Map.of("0", "first-host", "1", "new-host")));
  }

  @Test
  void shouldNotStartWithALiteralTokenWhenLiteralCredentialsAreRejected() {
    // given
    final var literal = broker(Map.of("auth", Map.of("token", "literal-token")), true);

    // when / then
    assertThatThrownBy(literal::start)
        .rootCause()
        .isInstanceOf(UnifiedConfigurationException.class)
        .hasMessageContaining("camunda.data.exporters.%s.args.auth.token".formatted(exporterId))
        .hasMessageNotContaining("literal-token");
  }

  private void setSecret(final String name, final String value) throws IOException {
    Files.writeString(secrets.resolve(name), value, StandardCharsets.UTF_8);
  }

  private void awaitConfigured(final Map<String, Object> arguments) {
    Awaitility.await("until the exporter is configured with " + arguments)
        .atMost(Duration.ofMinutes(2))
        .untilAsserted(() -> assertThat(CONFIGURED_ARGUMENTS).containsEntry(exporterId, arguments));
  }

  private TestStandaloneBroker broker(
      final Map<String, Object> arguments, final boolean rejectLiterals) {
    final var store = new FileStore();
    store.setPath(secrets.toString());
    return new TestStandaloneBroker()
        .withUnauthenticatedAccess()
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

  @CredentialArguments("auth.token")
  public static final class TokenExporter implements Exporter {

    @Override
    public void configure(final Context context) {
      CONFIGURED_ARGUMENTS.put(
          context.getConfiguration().getId(), context.getConfiguration().getArguments());
    }

    @Override
    public void export(final Record<?> record) {}
  }
}
