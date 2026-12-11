/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.SearchEngineConnectPropertiesOverride.Converter;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.search.connect.configuration.ConnectConfiguration;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.elasticsearch.ElasticsearchContainer;

/** Moves the clients of a tenant to a new password on an Elasticsearch with security on. */
class SearchTransportsIT {

  private static final String ELASTIC_USER = "elastic";
  private static final String ELASTIC_PASSWORD = "PASSWORD";
  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";

  private static final ElasticsearchContainer CONTAINER =
      TestSearchContainers.createDefaultElasticsearchContainer()
          .withPassword(ELASTIC_PASSWORD)
          .withEnv("xpack.security.enabled", "true")
          .waitingFor(
              TestSearchContainers.waitForClusterHealth()
                  .withBasicCredentials(ELASTIC_USER, ELASTIC_PASSWORD));

  private final RefreshableClients clients = new RefreshableClients();
  private final String username = "camunda-" + UUID.randomUUID();
  private final List<ElasticsearchClient> clientsToClose = new ArrayList<>();
  private ElasticsearchClient admin;
  private SearchTransports transports;

  @BeforeAll
  static void startElasticsearch() {
    CONTAINER.start();
  }

  @AfterAll
  static void stopElasticsearch() {
    CONTAINER.stop();
  }

  @BeforeEach
  void setUp() throws Exception {
    admin = connector(ELASTIC_USER, ELASTIC_PASSWORD).createClient();
    admin
        .security()
        .putRole(
            role ->
                role.name("camunda")
                    .cluster("monitor")
                    .indices(indices -> indices.names("*").privileges("all")));
    setPassword("Old_Pass123!");
  }

  @AfterEach
  void tearDown() throws Exception {
    for (final var client : clientsToClose) {
      client.close();
    }
    if (transports != null) {
      transports.close();
    }
    admin.security().deleteUser(user -> user.username(username));
    admin.close();
  }

  @Test
  void shouldKeepSendingRequestsAfterThePasswordChanges() throws Exception {
    // given
    final var camunda = tenant("Old_Pass123!");
    transports = SearchTransports.of(Map.of("tenant", camunda), clients);
    final var client = client(camunda);
    setPassword("New_Pass123!");
    assertThatThrownBy(() -> client.cluster().health())
        .isInstanceOfSatisfying(
            ElasticsearchException.class, e -> assertThat(e.status()).isEqualTo(401));

    // when
    refresh(Map.of(PASSWORD, "New_Pass123!"));

    // then
    assertThat(client.cluster().health().clusterName()).isNotEmpty();
  }

  @Test
  void shouldKeepTheOldPasswordWhenElasticsearchRejectsTheNewOne() throws Exception {
    // given
    final var camunda = tenant("Old_Pass123!");
    transports = SearchTransports.of(Map.of("tenant", camunda), clients);
    final var client = client(camunda);

    // when
    assertThatThrownBy(() -> refresh(Map.of(PASSWORD, "Wrong_Pass123!")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));

    // then
    assertThat(client.cluster().health().clusterName()).isNotEmpty();
  }

  private void setPassword(final String password) throws Exception {
    admin.security().putUser(user -> user.username(username).password(password).roles("camunda"));
  }

  private void refresh(final Map<String, String> values) {
    clients.forPhysicalTenant("tenant").keySet().forEach(client -> client.refresh(values));
  }

  private ElasticsearchClient client(final Camunda camunda) {
    final var connect = new Converter(camunda).convert();
    transports.attach("tenant", connect);
    final var client = new ElasticsearchConnector(connect).createClient();
    clientsToClose.add(client);
    return client;
  }

  private Camunda tenant(final String password) {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setUrl("http://" + CONTAINER.getHttpHostAddress());
    elasticsearch.setUsername(username);
    elasticsearch.setPassword(password);
    return camunda;
  }

  private static ElasticsearchConnector connector(final String username, final String password) {
    final var config = new ConnectConfiguration();
    config.setUrl("http://" + CONTAINER.getHttpHostAddress());
    config.setUsername(username);
    config.setPassword(password);
    return new ElasticsearchConnector(config);
  }
}
