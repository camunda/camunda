/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import static io.camunda.webapps.schema.SupportedVersions.TEST_OPENSEARCH_VERSION;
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
import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import io.camunda.zeebe.test.util.testcontainers.TestSearchContainers;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.opensearch.client.opensearch.OpenSearchClient;
import org.opensearch.client.transport.httpclient5.ResponseException;
import org.testcontainers.containers.GenericContainer;

@Tag("container")
class SearchTransportsIT {

  private static final String ADMIN_PASSWORD = "Test1!" + UUID.randomUUID();
  private static final String OLD_PASSWORD = "Old_Pass123!";
  private static final String NEW_PASSWORD = "New_Pass123!";

  @TestInstance(TestInstance.Lifecycle.PER_CLASS)
  abstract static class Rotation {
    String username;

    private final SecondaryStorageType type;
    private final GenericContainer<?> container;
    private final String adminUser;
    private final RefreshableClients clients = new RefreshableClients();
    private SearchTransports transports;

    Rotation(
        final SecondaryStorageType type,
        final GenericContainer<?> container,
        final String adminUser) {
      this.type = type;
      this.container = container;
      this.adminUser = adminUser;
    }

    @BeforeAll
    void start() {
      container.waitingFor(
          TestSearchContainers.waitForClusterHealth()
              .withBasicCredentials(adminUser, ADMIN_PASSWORD));
      container.start();
    }

    @AfterAll
    void stop() {
      container.stop();
    }

    @BeforeEach
    void setUp() throws Exception {
      username = "camunda-" + UUID.randomUUID();
      final var url = "http://" + container.getHost() + ":" + container.getMappedPort(9200);
      final var admin = new ConnectConfiguration();
      admin.setUrl(url);
      admin.setUsername(adminUser);
      admin.setPassword(ADMIN_PASSWORD);

      final var camunda = new Camunda();
      final var storage = camunda.getData().getSecondaryStorage();
      storage.setType(type);
      final var database = storage.getDocumentBasedDatabase();
      database.setUrl(url);
      database.setUsername(username);
      database.setPassword(OLD_PASSWORD);
      transports = SearchTransports.of(Map.of("tenant", camunda), clients);
      final var connect = new Converter(camunda).convert();
      transports.attach("tenant", connect);
      openClients(admin, connect);
      setPassword(OLD_PASSWORD);
    }

    @AfterEach
    void tearDown() throws Exception {
      try {
        closeClients();
      } finally {
        transports.close();
      }
    }

    @Test
    void shouldKeepSendingRequestsAfterThePasswordChanges() throws Exception {
      // given
      setPassword(NEW_PASSWORD);
      assertOldPasswordRejected();

      // when
      refresh(NEW_PASSWORD);

      // then
      assertThat(clusterName()).isNotEmpty();
    }

    @Test
    void shouldKeepTheOldPasswordWhenTheNewOneIsRejected() throws Exception {
      // given
      final var wrongPassword = "Wrong_Pass123!";

      // when
      assertThatThrownBy(() -> refresh(wrongPassword))
          .isInstanceOfSatisfying(
              ClientRefreshException.class,
              e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));

      // then
      assertThat(clusterName()).isNotEmpty();
    }

    private void refresh(final String password) {
      final var values = Map.of("data.secondary-storage." + type + ".password", password);
      clients.forPhysicalTenant("tenant").keySet().forEach(client -> client.refresh(values));
    }

    abstract void openClients(ConnectConfiguration admin, ConnectConfiguration connect)
        throws Exception;

    abstract void setPassword(String password) throws Exception;

    abstract String clusterName() throws Exception;

    abstract void assertOldPasswordRejected();

    abstract void closeClients() throws Exception;
  }

  @Nested
  class Elasticsearch extends Rotation {
    private ElasticsearchClient admin;
    private ElasticsearchClient client;

    Elasticsearch() {
      super(
          SecondaryStorageType.elasticsearch,
          TestSearchContainers.createDefaultElasticsearchContainer()
              .withPassword(ADMIN_PASSWORD)
              .withEnv("xpack.security.enabled", "true"),
          "elastic");
    }

    @Override
    void openClients(final ConnectConfiguration config, final ConnectConfiguration connect)
        throws Exception {
      admin = new ElasticsearchConnector(config).createClient();
      client = new ElasticsearchConnector(connect).createClient();
      admin
          .security()
          .putRole(
              role ->
                  role.name("camunda")
                      .cluster("monitor")
                      .indices(indices -> indices.names("*").privileges("all")));
    }

    @Override
    void setPassword(final String password) throws Exception {
      admin.security().putUser(user -> user.username(username).password(password).roles("camunda"));
    }

    @Override
    String clusterName() throws Exception {
      return client.cluster().health().clusterName();
    }

    @Override
    void assertOldPasswordRejected() {
      assertThatThrownBy(this::clusterName)
          .isInstanceOfSatisfying(
              ElasticsearchException.class, e -> assertThat(e.status()).isEqualTo(401));
    }

    @Override
    void closeClients() throws Exception {
      try (final var adminClient = admin;
          final var userClient = client) {
        adminClient.security().deleteUser(user -> user.username(username));
      }
    }
  }

  @Nested
  class OpenSearch extends Rotation {
    private OpenSearchClient admin;
    private OpenSearchClient client;

    OpenSearch() {
      super(
          SecondaryStorageType.opensearch,
          new GenericContainer<>("opensearchproject/opensearch:" + TEST_OPENSEARCH_VERSION)
              .withEnv("discovery.type", "single-node")
              .withEnv("OPENSEARCH_INITIAL_ADMIN_PASSWORD", ADMIN_PASSWORD)
              .withEnv("plugins.security.ssl.http.enabled", "false")
              .withExposedPorts(9200),
          "admin");
    }

    @Override
    void openClients(final ConnectConfiguration config, final ConnectConfiguration connect) {
      admin = new OpensearchConnector(config).createClient();
      client = new OpensearchConnector(connect).createClient();
    }

    @Override
    void setPassword(final String password) throws Exception {
      admin
          .security()
          .createUser(
              user ->
                  user.username(username)
                      .password(password)
                      .opendistroSecurityRoles("readall_and_monitor"));
    }

    @Override
    String clusterName() throws Exception {
      return client.cluster().health().clusterName();
    }

    @Override
    void assertOldPasswordRejected() {
      assertThatThrownBy(this::clusterName)
          .rootCause()
          .isInstanceOfSatisfying(
              ResponseException.class, e -> assertThat(e.status()).isEqualTo(401));
    }

    @Override
    void closeClients() throws Exception {
      try (final var adminTransport = admin._transport();
          final var transport = client._transport()) {
        admin.security().deleteUser(user -> user.username(username));
      }
    }
  }
}
