/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.head;
import static com.github.tomakehurst.wiremock.client.WireMock.headRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.unauthorized;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.camunda.application.commons.secrets.RefreshableClients;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.SearchEngineConnectPropertiesOverride.Converter;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.search.connect.es.ElasticsearchConnector;
import io.camunda.search.connect.jackson.JacksonConfiguration;
import io.camunda.search.connect.os.OpensearchConnector;
import io.camunda.search.connect.plugin.PluginRepository;
import io.camunda.search.connect.transport.Credentials;
import io.camunda.search.connect.transport.TransportLeases;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.secretstore.refresh.ClientRefreshException;
import java.io.Closeable;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

class SearchTransportsTest {

  @RegisterExtension
  static WireMockExtension server =
      WireMockExtension.newInstance()
          .options(WireMockConfiguration.wireMockConfig().dynamicPort())
          .build();

  private static final String PASSWORD = "data.secondary-storage.elasticsearch.password";
  private static final String HEALTH =
      """
      {"cluster_name":"camunda","status":"green","timed_out":false,"number_of_nodes":1,
      "number_of_data_nodes":1,"active_primary_shards":0,"active_shards":0,
      "relocating_shards":0,"initializing_shards":0,"unassigned_shards":0,
      "unassigned_primary_shards":0,"delayed_unassigned_shards":0,"number_of_pending_tasks":0,
      "number_of_in_flight_fetch":0,"task_max_waiting_in_queue_millis":0,
      "active_shards_percent_as_number":100.0}
      """;
  private static final String SCHEMA_VERSION =
      """
      {"_index":"metadata","_id":"schema-version","found":true,"_source":{}}
      """;

  private final RefreshableClients clients = new RefreshableClients();
  private final Map<String, Camunda> tenants = new LinkedHashMap<>();
  private final List<AutoCloseable> closeables = new ArrayList<>();
  private SearchTransports transports;

  @BeforeEach
  void setUp() {
    for (final var password : new String[] {"old", "new"}) {
      server.stubFor(
          authorized(get(urlPathEqualTo("/_cluster/health")), password)
              .willReturn(okJson(HEALTH).withHeader("X-Elastic-Product", "Elasticsearch")));
      server.stubFor(
          authorized(get(urlPathMatching("/.*/_doc/schema-version")), password)
              .willReturn(okJson(SCHEMA_VERSION).withHeader("X-Elastic-Product", "Elasticsearch")));
      server.stubFor(
          authorized(head(urlEqualTo("/index")), password)
              .willReturn(okJson("{}").withHeader("X-Elastic-Product", "Elasticsearch")));
    }
    server.stubFor(
        get(urlPathEqualTo("/_cluster/health"))
            .atPriority(10)
            .willReturn(unauthorized().withHeader("X-Elastic-Product", "Elasticsearch")));
  }

  @AfterEach
  void tearDown() throws Exception {
    for (final var closeable : closeables) {
      closeable.close();
    }
    if (transports != null) {
      transports.close();
    }
  }

  @Test
  void shouldMoveEveryClientOfTheTenantToTheNewPasswordAfterOneCheck() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    final var first = elasticsearchClient("tenant-a");
    final var second = elasticsearchClient("tenant-a");

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));
    first.indices().exists(request -> request.index("index"));
    second.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        2,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
    server.verify(
        1,
        getRequestedFor(urlPathEqualTo("/_cluster/health"))
            .withHeader("Authorization", equalTo(basic("new"))));
    server.verify(
        1,
        getRequestedFor(urlPathMatching("/.*/_doc/schema-version"))
            .withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldKeepTheOldPasswordWhenTheNewOneIsRejected() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    final var client = elasticsearchClient("tenant-a");

    // when
    assertThatThrownBy(() -> refresh("tenant-a", Map.of(PASSWORD, "wrong")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("old"))));
  }

  @Test
  void shouldTellWhenTheOpenSearchServiceRejectsTheNewPassword() {
    // given
    final var camunda = elasticsearch(server.baseUrl());
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.opensearch);
    camunda.getData().getSecondaryStorage().getOpensearch().setUrl(server.baseUrl());
    camunda.getData().getSecondaryStorage().getOpensearch().setUsername("user");
    camunda.getData().getSecondaryStorage().getOpensearch().setPassword("old");
    tenants.put("tenant-a", camunda);
    transports = SearchTransports.of(tenants, clients);
    final var connect = new Converter(camunda).convert();
    transports.attach("tenant-a", connect);
    closeables.add(new OpensearchConnector(connect).createClient()._transport());

    // when / then
    assertThatThrownBy(
            () ->
                refresh("tenant-a", Map.of("data.secondary-storage.opensearch.password", "wrong")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldTellWhenTheServiceCannotBeReached() {
    // given
    tenants.put("tenant-a", elasticsearch("http://localhost:1"));
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");

    // when / then
    assertThatThrownBy(() -> refresh("tenant-a", Map.of(PASSWORD, "new")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.UNREACHABLE));
  }

  @Test
  void shouldBuildLaterClientsWithTheNewPassword() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");
    refresh("tenant-a", Map.of(PASSWORD, "new"));

    // when
    elasticsearchClient("tenant-a").indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldOnlyMoveTheClientsOfTheRefreshedTenant() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    tenants.put("tenant-b", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");
    final var other = elasticsearchClient("tenant-b");

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));
    other.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("old"))));
  }

  @Test
  void shouldStopTakingNewValuesOnceClosed() {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    assertThat(clients.forPhysicalTenant("tenant-a").keySet())
        .singleElement()
        .satisfies(
            client -> {
              assertThat(client.name()).isEqualTo("elasticsearch");
              assertThat(client.properties())
                  .containsExactlyInAnyOrder(
                      "data.secondary-storage.elasticsearch.username", PASSWORD);
            });

    // when
    transports.close();

    // then
    assertThat(clients.forPhysicalTenant("tenant-a")).isEmpty();
  }

  @Test
  void shouldMoveTheOtherClientsWhenOneIsClosedDuringTheRefresh() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    final var client = elasticsearchClient("tenant-a");
    final var connect = new Converter(tenants.get("tenant-a")).convert();
    transports.attach("tenant-a", connect);
    final var closing = new AtomicReference<TransportLeases<Closeable>>();
    closing.set(
        connect
            .replaceableTransports()
            .leases(
                new Credentials("user", "old"),
                credentials -> {
                  if ("new".equals(credentials.password())) {
                    closing.get().close();
                  }
                  return () -> {};
                }));

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldKeepTheCheckedPasswordAndRetryTheClientThatCouldNotMove() throws Exception {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    final var client = elasticsearchClient("tenant-a");
    final var failBuild = new AtomicBoolean(true);
    final var built = new CopyOnWriteArrayList<String>();
    leases(
        "tenant-a",
        credentials -> {
          if ("new".equals(credentials.password()) && failBuild.get()) {
            throw new IllegalStateException("cannot build");
          }
          built.add(credentials.password());
          final var connect = new Converter(tenants.get("tenant-a")).convert();
          connect.setUsername(credentials.username());
          connect.setPassword(credentials.password());
          return new ElasticsearchConnector(connect).createClient()._transport();
        });
    assertThatThrownBy(() -> refresh("tenant-a", Map.of(PASSWORD, "new")))
        .isInstanceOf(ClientRefreshException.class);

    // when
    failBuild.set(false);
    refresh("tenant-a", Map.of(PASSWORD, "new"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
    assertThat(built).containsExactly("old", "new");
  }

  @Test
  void shouldBuildReplacementTransportsInTheTenantsCurrentThreadGroup() {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    final Map<String, ThreadGroup> groups = new LinkedHashMap<>();
    transports = SearchTransports.of(tenants, clients, id -> Optional.ofNullable(groups.get(id)));
    elasticsearchClient("tenant-a");
    final var builtIn = new AtomicReference<ThreadGroup>();
    leases(
        "tenant-a",
        credentials -> {
          builtIn.set(Thread.currentThread().getThreadGroup());
          return () -> {};
        });
    final var tenantThreads = new ThreadGroup("physical-tenant-a");
    groups.put("tenant-a", tenantThreads);

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));

    // then
    assertThat(builtIn.get()).isSameAs(tenantThreads);
  }

  @Test
  void shouldCloseTheReplacedTransport() {
    // given
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");
    final var closed = new CopyOnWriteArrayList<String>();
    leases("tenant-a", credentials -> () -> closed.add(credentials.password()));

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));

    // then
    Awaitility.await("the replaced transport is closed")
        .untilAsserted(() -> assertThat(closed).containsExactly("old"));
  }

  @Test
  void shouldNotReadTheClusterHealthWhenTheHealthCheckIsOff() throws Exception {
    // given
    final var camunda = elasticsearch(server.baseUrl());
    camunda.getData().getSecondaryStorage().getElasticsearch().setHealthCheckEnabled(false);
    tenants.put("tenant-a", camunda);
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");

    // when
    refresh("tenant-a", Map.of(PASSWORD, "new"));

    // then
    server.verify(0, getRequestedFor(urlPathEqualTo("/_cluster/health")));
    server.verify(
        1,
        getRequestedFor(urlPathMatching("/.*/_doc/schema-version"))
            .withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldTellWhenTheNewUserMayNotReadTheSchema() {
    // given
    server.stubFor(
        authorized(get(urlPathMatching("/.*/_doc/schema-version")), "denied")
            .willReturn(
                aResponse()
                    .withStatus(403)
                    .withHeader("X-Elastic-Product", "Elasticsearch")
                    .withHeader("Content-Type", "application/json")
                    .withBody(
                        """
                        {"error":{"type":"security_exception","reason":"denied"},"status":403}
                        """)));
    server.stubFor(
        authorized(get(urlPathEqualTo("/_cluster/health")), "denied")
            .willReturn(okJson(HEALTH).withHeader("X-Elastic-Product", "Elasticsearch")));
    tenants.put("tenant-a", elasticsearch(server.baseUrl()));
    transports = SearchTransports.of(tenants, clients);
    elasticsearchClient("tenant-a");

    // when / then
    assertThatThrownBy(() -> refresh("tenant-a", Map.of(PASSWORD, "denied")))
        .isInstanceOfSatisfying(
            ClientRefreshException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldMoveAnOpenSearchClientToTheNewPassword() throws Exception {
    // given
    final var camunda = elasticsearch(server.baseUrl());
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.opensearch);
    camunda.getData().getSecondaryStorage().getOpensearch().setUrl(server.baseUrl());
    camunda.getData().getSecondaryStorage().getOpensearch().setUsername("user");
    camunda.getData().getSecondaryStorage().getOpensearch().setPassword("old");
    tenants.put("tenant-a", camunda);
    transports = SearchTransports.of(tenants, clients);
    final var connect = new Converter(camunda).convert();
    transports.attach("tenant-a", connect);
    final var client = new OpensearchConnector(connect).createClient();
    closeables.add(client._transport());

    // when
    refresh("tenant-a", Map.of("data.secondary-storage.opensearch.password", "new"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldKeepAnOldTransportForAsLongAsARequestMayTake() {
    // given
    final var defaults = new Converter(elasticsearch(server.baseUrl())).convert();
    final var configured = new Converter(elasticsearch(server.baseUrl())).convert();
    configured.setConnectTimeout(10_000);
    configured.setSocketTimeout(120_000);
    configured.setUrls(List.of("http://a:9200", "http://b:9200", "http://c:9200"));
    final var waitingForever = new Converter(elasticsearch(server.baseUrl())).convert();
    waitingForever.setSocketTimeout(0);

    // when
    final var drainedWithDefaults = SearchTransports.drainTimeout(defaults);
    final var drainedAsConfigured = SearchTransports.drainTimeout(configured);
    final var drainedWaitingForever = SearchTransports.drainTimeout(waitingForever);

    // then
    assertThat(drainedWithDefaults).isEqualTo(Duration.ofMinutes(4).plusSeconds(5));
    assertThat(drainedAsConfigured).isEqualTo(Duration.ofMinutes(10));
    assertThat(drainedWaitingForever).isEqualTo(Duration.ofHours(1));
  }

  @Test
  void shouldRotateBasicCredentialsWhenAwsCredentialsAreUnavailable() throws Exception {
    // given
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.opensearch);
    final var database = camunda.getData().getSecondaryStorage().getOpensearch();
    database.setUrl(server.baseUrl());
    database.setAwsEnabled(true);
    database.setUsername("user");
    database.setPassword("old");
    transports = SearchTransports.of(Map.of("tenant-a", camunda), clients);
    final var connect = new Converter(camunda).convert();
    transports.attach("tenant-a", connect);
    final var client =
        new OpensearchConnector(
                connect,
                new JacksonConfiguration(connect).createObjectMapper(),
                () -> {
                  throw new IllegalStateException("AWS unavailable");
                },
                new PluginRepository())
            .createClient();
    closeables.add(client._transport());

    // when
    refresh("tenant-a", Map.of("data.secondary-storage.opensearch.password", "new"));
    client.indices().exists(request -> request.index("index"));

    // then
    server.verify(
        1,
        headRequestedFor(urlEqualTo("/index")).withHeader("Authorization", equalTo(basic("new"))));
  }

  private ElasticsearchClient elasticsearchClient(final String tenantId) {
    final var connect = new Converter(tenants.get(tenantId)).convert();
    transports.attach(tenantId, connect);
    final var client = new ElasticsearchConnector(connect).createClient();
    closeables.add(client);
    return client;
  }

  private void leases(final String tenantId, final Function<Credentials, Closeable> factory) {
    final var connect = new Converter(tenants.get(tenantId)).convert();
    transports.attach(tenantId, connect);
    closeables.add(connect.replaceableTransports().leases(new Credentials("user", "old"), factory));
  }

  private void refresh(final String tenantId, final Map<String, String> values) {
    clients.forPhysicalTenant(tenantId).keySet().forEach(client -> client.refresh(values));
  }

  private static Camunda elasticsearch(final String url) {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setUrl(url);
    elasticsearch.setUsername("user");
    elasticsearch.setPassword("old");
    return camunda;
  }

  private static MappingBuilder authorized(final MappingBuilder request, final String password) {
    return request.withHeader("Authorization", equalTo(basic(password)));
  }

  private static String basic(final String password) {
    return "Basic "
        + Base64.getEncoder().encodeToString(("user:" + password).getBytes(StandardCharsets.UTF_8));
  }
}
