/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.exporter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.camunda.application.commons.exporter.RefreshableExporters.Check;
import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.data.Exporter;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.secretstore.refresh.RefreshableClient;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class RefreshableExportersTest {

  private static final String TENANT = "tenant-a";
  private static final String USERNAME = "data.secondary-storage.elasticsearch.username";
  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";
  private static final String CAMUNDA_EXPORTER = "io.camunda.exporter.CamundaExporter";
  private static final String ELASTICSEARCH_EXPORTER =
      "io.camunda.zeebe.exporter.ElasticsearchExporter";

  private final RefreshableClients clients = new RefreshableClients();
  private final List<Map<String, ?>> checked = new ArrayList<>();
  private final List<Restarted> restarts = new ArrayList<>();
  private Check check = checked::add;
  private CompletableFuture<Void> restartResult = CompletableFuture.completedFuture(null);
  private @Nullable RefreshableExporters exporters;

  @AfterEach
  void tearDown() {
    if (exporters != null) {
      exporters.close();
    }
  }

  @Test
  void shouldRestartTheCamundaExporterWithTheNewPasswordOfTheSecondaryStorage() {
    // given
    register(secondaryStorage());
    final var exporter = onlyClient();

    // when
    exporter.refresh(Map.of(PASSWORD, "new"));

    // then
    assertThat(exporter.properties()).containsExactlyInAnyOrder(USERNAME, PASSWORD);
    assertThat(checked).singleElement().satisfies(args -> assertConnectedWith(args, "new"));
    assertThat(restarts)
        .singleElement()
        .satisfies(
            restart -> {
              assertThat(restart.physicalTenantId()).isEqualTo(TENANT);
              assertThat(restart.exporterId()).isEqualTo("camundaexporter");
              assertConnectedWith(restart.args(), "new");
            });
  }

  @Test
  void shouldKeepTheExporterWhenItsNewArgumentsFailTheirCheck() {
    // given
    check =
        args -> {
          throw ClientCheckException.authenticationFailed("rejected", null);
        };
    register(secondaryStorage());

    // when / then
    assertThatThrownBy(() -> onlyClient().refresh(Map.of(PASSWORD, "wrong")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
    assertThat(restarts).isEmpty();
  }

  @Test
  void shouldRestartFromTheArgumentsOfTheLastRestart() {
    // given
    register(secondaryStorage());
    final var exporter = onlyClient();
    exporter.refresh(Map.of(USERNAME, "other-user", PASSWORD, "new"));

    // when
    exporter.refresh(Map.of(USERNAME, "other-user", PASSWORD, "newer"));

    // then
    assertThat(restarts.getLast().args())
        .extractingByKey("connect")
        .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
        .containsEntry("username", "other-user")
        .containsEntry("password", "newer");
  }

  @Test
  void shouldRestartEachCamundaExporterOfADualRegionSetupWithItsOwnPassword() {
    // given
    final var camunda = secondaryStorage();
    camunda
        .getData()
        .getExporters()
        .put(
            "camundaregion2",
            exporter(
                CAMUNDA_EXPORTER,
                Map.of(
                    "connect",
                    Map.of("url", "http://region2:9200", "username", "user", "password", "old"))));
    register(camunda);
    final var region2Password = "data.exporters.camundaregion2.args.connect.password";
    final var region2 =
        clients.forPhysicalTenant(TENANT).keySet().stream()
            .filter(client -> client.properties().contains(region2Password))
            .findFirst()
            .orElseThrow();

    // when
    region2.refresh(Map.of(region2Password, "new"));

    // then
    assertThat(clients.forPhysicalTenant(TENANT)).hasSize(2);
    assertThat(restarts)
        .singleElement()
        .satisfies(
            restart -> {
              assertThat(restart.exporterId()).isEqualTo("camundaregion2");
              assertConnectedWith(restart.args(), "new");
            });
  }

  @Test
  void shouldNotInheritSecondaryStorageCredentialsForAnotherClassWithTheCamundaExporterId() {
    // given
    final var camunda = secondaryStorage();
    camunda
        .getData()
        .getExporters()
        .put(
            "camundaexporter",
            exporter(ELASTICSEARCH_EXPORTER, Map.of("url", "http://other:9200")));

    // when
    register(camunda);

    // then
    assertThat(clients.forPhysicalTenant(TENANT)).isEmpty();
  }

  @Test
  void shouldTakeTheCamundaExportersOwnPasswordOverThatOfTheSecondaryStorage() {
    // given
    final var camunda = secondaryStorage();
    camunda
        .getData()
        .getExporters()
        .put(
            "camundaexporter",
            exporter(CAMUNDA_EXPORTER, Map.of("connect", Map.of("password", "own"))));
    register(camunda);

    // when
    onlyClient().refresh(Map.of(USERNAME, "new-user"));

    // then
    assertThat(onlyClient().properties())
        .containsExactlyInAnyOrder(
            USERNAME, "data.exporters.camundaexporter.args.connect.password");
    assertThat(restarts)
        .singleElement()
        .extracting(restart -> restart.args().get("connect"))
        .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
        .containsEntry("username", "new-user")
        .containsEntry("password", "own");
  }

  @Test
  void shouldTrackTheOriginalPropertyWhenTheBrokerNormalizesAnOverride() {
    // given
    final var camunda = secondaryStorage();
    camunda
        .getData()
        .getExporters()
        .put(
            "camundaexporter",
            exporter(CAMUNDA_EXPORTER, Map.of("connect", Map.of("PASSWORD", "own"))));
    register(camunda);
    final var property = "data.exporters.camundaexporter.args.connect.PASSWORD";

    // when
    onlyClient().refresh(Map.of(property, "rotated"));

    // then
    assertThat(onlyClient().properties()).containsExactlyInAnyOrder(USERNAME, property);
    assertConnectedWith(restarts.getFirst().args(), "rotated");
  }

  @Test
  void shouldRestartAnElasticsearchExporterWithItsNewPassword() {
    // given
    final var password = "data.exporters.optimize.args.authentication.password";
    register(
        withExporter(
            "optimize",
            exporter(
                ELASTICSEARCH_EXPORTER,
                Map.of(
                    "url",
                    "http://elasticsearch:9200",
                    "authentication",
                    Map.of("username", "user", "password", "old")))));

    // when
    onlyClient().refresh(Map.of(password, "new"));

    // then
    assertThat(restarts)
        .singleElement()
        .satisfies(
            restart ->
                assertThat(restart.args())
                    .containsEntry("url", "http://elasticsearch:9200")
                    .containsEntry(
                        "authentication", Map.of("username", "user", "password", "new")));
  }

  @Test
  void shouldNotRegisterAnExporterThatCantBeChecked() {
    // given
    final var camunda = secondaryStorage();

    // when
    register(camunda, exporter -> Optional.empty());

    // then
    assertThat(clients.forPhysicalTenant(TENANT)).isEmpty();
  }

  @Test
  void shouldRestartAnotherExporterWithItsNewArgumentsWithoutACheck() {
    // given
    final var token = "data.exporters.custom.args.auth.tokens[1]";
    register(
        withExporter(
            "custom",
            exporter(
                "com.acme.CustomExporter",
                Map.of(
                    "url",
                    "http://custom",
                    "auth",
                    Map.of("tokens", List.of("first", "old"), "retries", 3)))));
    final var exporter = onlyClient();

    // when
    exporter.refresh(Map.of(token, "new"));

    // then
    assertThat(exporter.properties())
        .containsExactlyInAnyOrder(
            "data.exporters.custom.args.url", "data.exporters.custom.args.auth.tokens[0]", token);
    assertThat(checked).isEmpty();
    assertThat(restarts)
        .singleElement()
        .satisfies(
            restart ->
                assertThat(restart.args())
                    .containsEntry("url", "http://custom")
                    .containsEntry(
                        "auth", Map.of("tokens", List.of("first", "new"), "retries", 3)));
  }

  @Test
  void shouldNotLookAtTheArgumentsOfAnExporterWithoutCredentials() {
    // given
    final var camunda =
        withExporter(
            "elasticsearch",
            exporter(
                "io.camunda.zeebe.exporter.ElasticsearchExporter",
                Map.of("url", "http://elasticsearch:9200")));

    // when
    register(
        camunda,
        exporter -> {
          throw new IllegalArgumentException("unreadable arguments");
        });

    // then
    assertThat(clients.forPhysicalTenant(TENANT)).isEmpty();
  }

  @Test
  void shouldInterruptACheckThatDoesNotFinishInTime() {
    // given
    final var release = new CountDownLatch(1);
    final var closed = new CompletableFuture<Void>();
    final Check blocked =
        args -> {
          try {
            release.await();
          } finally {
            closed.complete(null);
          }
        };

    // when / then
    try {
      assertThatThrownBy(
              () ->
                  RefreshableExporters.validate(
                      blocked, Map.of(), "exporter", Duration.ofSeconds(1)))
          .isInstanceOf(ClientRefreshException.class)
          .hasCauseInstanceOf(TimeoutException.class);
      assertThat(closed).succeedsWithin(Duration.ofSeconds(5));
    } finally {
      release.countDown();
    }
  }

  @Test
  void shouldReportAFailedRestart() {
    // given
    register(secondaryStorage());
    restartResult = CompletableFuture.failedFuture(new IllegalStateException("not started"));

    // when / then
    assertThatThrownBy(() -> onlyClient().refresh(Map.of(PASSWORD, "new")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> {
              assertThat(e.outcome()).isEqualTo(Outcome.FAILED);
              assertThat(e).hasRootCauseMessage("not started");
            });
  }

  @Test
  void shouldStopRefreshingTheExportersOnClose() {
    // given
    register(secondaryStorage());

    // when
    exporters.close();

    // then
    assertThat(clients.forPhysicalTenant(TENANT)).isEmpty();
  }

  private void register(final Camunda camunda) {
    register(camunda, exporter -> Optional.of(args -> check.check(args)));
  }

  private void register(
      final Camunda camunda, final Function<ExporterCfg, Optional<Check>> checks) {
    exporters =
        RefreshableExporters.register(
            Map.of(TENANT, camunda),
            Map.of(TENANT, BrokerBasedPropertiesOverride.convert(camunda).getExporters()),
            clients,
            checks,
            (tenantId, exporterId, args) -> {
              restarts.add(new Restarted(tenantId, exporterId, args));
              return restartResult;
            });
  }

  private RefreshableClient onlyClient() {
    final var registered = clients.forPhysicalTenant(TENANT).keySet();
    assertThat(registered).hasSize(1);
    return registered.iterator().next();
  }

  private static void assertConnectedWith(final Map<String, ?> args, final String password) {
    assertThat(args)
        .extractingByKey("connect")
        .asInstanceOf(InstanceOfAssertFactories.map(String.class, Object.class))
        .containsEntry("password", password)
        .containsEntry("username", "user");
  }

  private static Camunda secondaryStorage() {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setUrl("http://elasticsearch:9200");
    elasticsearch.setUsername("user");
    elasticsearch.setPassword("old");
    return camunda;
  }

  private static Camunda withExporter(final String exporterId, final Exporter exporter) {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.none);
    camunda.getData().getExporters().put(exporterId, exporter);
    return camunda;
  }

  private static Exporter exporter(final String className, final Map<String, Object> args) {
    final var exporter = new Exporter();
    exporter.setClassName(className);
    exporter.setArgs(new LinkedHashMap<>(args));
    return exporter;
  }

  private record Restarted(
      String physicalTenantId, String exporterId, Map<String, @Nullable Object> args) {}
}
