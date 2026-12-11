/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;

/** Checks the new password of an exporter against an Elasticsearch with security on. */
class SearchExporterChecksIT {

  private static final String ELASTIC_USER = "elastic";
  private static final String ELASTIC_PASSWORD = "PASSWORD";

  private static final ElasticsearchContainer CONTAINER =
      TestSearchContainers.createDefaultElasticsearchContainer()
          .withPassword(ELASTIC_PASSWORD)
          .withEnv("xpack.security.enabled", "true")
          .waitingFor(
              TestSearchContainers.waitForClusterHealth()
                  .withBasicCredentials(ELASTIC_USER, ELASTIC_PASSWORD));

  private final String username = "exporter-" + UUID.randomUUID();
  private ElasticsearchClient admin;

  @BeforeAll
  static void startElasticsearch() {
    CONTAINER.start();
  }

  @AfterAll
  static void stopElasticsearch() {
    CONTAINER.stop();
  }

  @BeforeEach
  void setUp() {
    admin = connector().createClient();
  }

  @AfterEach
  void tearDown() throws Exception {
    admin.security().deleteUser(user -> user.username(username));
    admin.close();
  }

  @Test
  void shouldAcceptTheNewPasswordOfTheCamundaExporter() throws Exception {
    // given
    putUser("camunda-exporter", true, "New_Pass123!");
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setUrl(url());
    elasticsearch.setUsername(username);
    elasticsearch.setPassword("Old_Pass123!");
    final var exporter =
        BrokerBasedPropertiesOverride.convert(camunda).getExporters().get("camundaexporter");

    // when
    final var check = SearchExporterChecks.of(exporter).orElseThrow();

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "connect", "New_Pass123!")))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldAcceptTheNewPasswordOfAnElasticsearchExporterWhoseUserMayOnlyWriteItsIndices()
      throws Exception {
    // given
    putUser("record-exporter", false, "New_Pass123!");
    final var exporter = recordExporter();

    // when
    final var check = SearchExporterChecks.of(exporter).orElseThrow();

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "authentication", "New_Pass123!")))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldRejectANewPasswordOfAnElasticsearchExporterThatElasticsearchDoesntAccept()
      throws Exception {
    // given
    putUser("record-exporter", false, "Old_Pass123!");
    final var exporter = recordExporter();

    // when
    final var check = SearchExporterChecks.of(exporter).orElseThrow();

    // then
    assertThatThrownBy(
            () -> check.check(withPassword(exporter, "authentication", "Wrong_Pass123!")))
        .isInstanceOfSatisfying(
            ClientCheckException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  private ExporterCfg recordExporter() {
    final var exporter = new ExporterCfg();
    exporter.setClassName("io.camunda.zeebe.exporter.ElasticsearchExporter");
    exporter.setArgs(
        new LinkedHashMap<>(
            Map.of(
                "url",
                url(),
                "authentication",
                Map.of("username", username, "password", "Old_Pass123!"))));
    return exporter;
  }

  /**
   * @param monitor whether the user may read the cluster's state, which a user that only writes
   *     records may not
   */
  private void putUser(final String role, final boolean monitor, final String password)
      throws Exception {
    admin
        .security()
        .putRole(
            request ->
                request
                    .name(role)
                    .cluster(monitor ? List.of("monitor") : List.of())
                    .indices(
                        indices ->
                            indices
                                .names(monitor ? "*" : "zeebe-record*")
                                .privileges(monitor ? List.of("all") : List.of("write"))));
    admin.security().putUser(user -> user.username(username).password(password).roles(role));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> withPassword(
      final ExporterCfg exporter, final String section, final String password) {
    final var args = new LinkedHashMap<>(exporter.getArgs());
    final var credentials = new LinkedHashMap<>((Map<String, Object>) args.get(section));
    credentials.put("password", password);
    args.put(section, credentials);
    return args;
  }

  private static String url() {
    return "http://" + CONTAINER.getHttpHostAddress();
  }

  private static ElasticsearchConnector connector() {
    final var config = new ConnectConfiguration();
    config.setUrl(url());
    config.setUsername(ELASTIC_USER);
    config.setPassword(ELASTIC_PASSWORD);
    return new ElasticsearchConnector(config);
  }
}
