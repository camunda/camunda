/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.search;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.any;
import static com.github.tomakehurst.wiremock.client.WireMock.anyUrl;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.okJson;
import static com.github.tomakehurst.wiremock.client.WireMock.unauthorized;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.github.tomakehurst.wiremock.client.MappingBuilder;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import io.camunda.application.commons.exporter.RefreshableExporters.Check;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.beanoverrides.BrokerBasedPropertiesOverride;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.secretstore.refresh.ClientCheckException;
import io.camunda.secretstore.refresh.ClientCheckException.Outcome;
import io.camunda.zeebe.broker.system.configuration.ExporterCfg;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;

class SearchExporterChecksTest {

  @RegisterExtension
  static WireMockExtension server =
      WireMockExtension.newInstance()
          .options(WireMockConfiguration.wireMockConfig().dynamicPort())
          .build();

  private static final String CAMUNDA_EXPORTER = "io.camunda.exporter.CamundaExporter";
  private static final String ELASTICSEARCH_EXPORTER =
      "io.camunda.zeebe.exporter.ElasticsearchExporter";
  private static final String OPENSEARCH_EXPORTER =
      "io.camunda.zeebe.exporter.opensearch.OpensearchExporter";
  private static final String SCHEMA_VERSION =
      """
      {"_index":"metadata","_id":"schema-version","found":true,"_source":{}}
      """;
  private static final String FORBIDDEN =
      """
      {"error":{"root_cause":[{"type":"security_exception","reason":"unauthorized"}],
      "type":"security_exception","reason":"unauthorized"},"status":403}
      """;

  @BeforeEach
  void setUp() {
    server.stubFor(
        any(anyUrl())
            .atPriority(10)
            .willReturn(unauthorized().withHeader("X-Elastic-Product", "Elasticsearch")));
    server.stubFor(
        authorized(get(urlPathMatching("/.*/_doc/schema-version")), "new")
            .willReturn(okJson(SCHEMA_VERSION).withHeader("X-Elastic-Product", "Elasticsearch")));
    server.stubFor(
        authorized(get(urlPathEqualTo("/")), "new")
            .willReturn(
                aResponse()
                    .withStatus(403)
                    .withHeader("Content-Type", "application/json")
                    .withHeader("X-Elastic-Product", "Elasticsearch")
                    .withBody(FORBIDDEN)));
  }

  @Test
  void shouldReadTheSchemaVersionWithTheCamundaExportersNewPassword() {
    // given
    final var exporter = camundaExporter();

    // when
    final var check = check(exporter);

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "connect", "new")))
        .doesNotThrowAnyException();
    server.verify(
        getRequestedFor(urlPathMatching("/.*/_doc/schema-version"))
            .withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldRejectAPasswordTheServiceDoesntAcceptForTheCamundaExporter() {
    // given
    final var check = check(camundaExporter());

    // when / then
    assertThatThrownBy(() -> check.check(withPassword(camundaExporter(), "connect", "wrong")))
        .isInstanceOfSatisfying(
            ClientCheckException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldAcceptANewPasswordOfAnElasticsearchExporterWhoseUserMayNotReadTheService() {
    // given
    final var exporter = recordExporter(ELASTICSEARCH_EXPORTER);

    // when
    final var check = check(exporter);

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "authentication", "new")))
        .doesNotThrowAnyException();
    server.verify(
        getRequestedFor(urlPathEqualTo("/")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldReadTheSchemaVersionWithTheNewPasswordOfACamundaExporterOnOpensearch() {
    // given
    final var exporter = camundaExporterOnOpensearch(false);

    // when
    final var check = check(exporter);

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "connect", "new")))
        .doesNotThrowAnyException();
    server.verify(
        getRequestedFor(urlPathMatching("/.*/_doc/schema-version"))
            .withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldAcceptANewPasswordOfAnOpensearchExporterWhoseUserMayNotReadTheService() {
    // given
    final var exporter = recordExporter(OPENSEARCH_EXPORTER);

    // when
    final var check = check(exporter);

    // then
    assertThatCode(() -> check.check(withPassword(exporter, "authentication", "new")))
        .doesNotThrowAnyException();
    server.verify(
        getRequestedFor(urlPathEqualTo("/")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldRejectAPasswordTheServiceDoesntAcceptForAnOpensearchExporter() {
    // given
    final var exporter = recordExporter(OPENSEARCH_EXPORTER);

    // when
    final var check = check(exporter);

    // then
    assertThatThrownBy(() -> check.check(withPassword(exporter, "authentication", "wrong")))
        .isInstanceOfSatisfying(
            ClientCheckException.class,
            e -> assertThat(e.outcome()).isEqualTo(Outcome.AUTHENTICATION_FAILED));
  }

  @Test
  void shouldCheckTheNewPasswordWhenTheOpensearchExporterFallsBackToBasic() throws Exception {
    // given
    final var exporter = recordExporter(OPENSEARCH_EXPORTER);
    exporter.getArgs().put("aws", Map.of("enabled", true));
    final var check =
        SearchExporterChecks.of(exporter, SearchExporterChecksTest::unavailableAwsCredentials)
            .orElseThrow();

    // when
    check.check(withPassword(exporter, "authentication", "new"));

    // then
    server.verify(
        getRequestedFor(urlPathEqualTo("/")).withHeader("Authorization", equalTo(basic("new"))));
  }

  @Test
  void shouldCheckTheNewPasswordWhenTheCamundaExporterFallsBackToBasic() throws Exception {
    // given
    final var exporter = camundaExporterOnOpensearch(true);
    final var check =
        SearchExporterChecks.of(exporter, SearchExporterChecksTest::unavailableAwsCredentials)
            .orElseThrow();

    // when
    check.check(withPassword(exporter, "connect", "new"));

    // then
    server.verify(
        getRequestedFor(urlPathMatching("/.*/_doc/schema-version"))
            .withHeader("Authorization", equalTo(basic("new"))));
  }

  private static DefaultCredentialsProvider unavailableAwsCredentials() {
    final var provider = mock(DefaultCredentialsProvider.class);
    when(provider.resolveCredentials()).thenThrow(new IllegalStateException("AWS unavailable"));
    return provider;
  }

  @Test
  void shouldNotCheckAnExporterThatDoesntWriteToElasticsearchOrOpensearch() {
    // given
    final var exporter = new ExporterCfg();
    exporter.setClassName("com.acme.CustomExporter");
    exporter.setArgs(new LinkedHashMap<>());

    // when
    final var check = SearchExporterChecks.of(exporter);

    // then
    assertThat(check).isEmpty();
  }

  private static Check check(final ExporterCfg exporter) {
    return SearchExporterChecks.of(exporter).orElseThrow();
  }

  private static ExporterCfg camundaExporter() {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.elasticsearch);
    final var elasticsearch = camunda.getData().getSecondaryStorage().getElasticsearch();
    elasticsearch.setUrl(server.baseUrl());
    elasticsearch.setUsername("user");
    elasticsearch.setPassword("old");
    return BrokerBasedPropertiesOverride.convert(camunda).getExporters().get("camundaexporter");
  }

  private static ExporterCfg camundaExporterOnOpensearch(final boolean awsEnabled) {
    final var camunda = new Camunda();
    camunda.getData().getSecondaryStorage().setType(SecondaryStorageType.opensearch);
    final var opensearch = camunda.getData().getSecondaryStorage().getOpensearch();
    opensearch.setAwsEnabled(awsEnabled);
    opensearch.setUrl(server.baseUrl());
    opensearch.setUsername("user");
    opensearch.setPassword("old");
    return BrokerBasedPropertiesOverride.convert(camunda).getExporters().get("camundaexporter");
  }

  private static ExporterCfg recordExporter(final String className) {
    final var exporter = new ExporterCfg();
    exporter.setClassName(className);
    exporter.setArgs(
        new LinkedHashMap<>(
            Map.of(
                "url",
                server.baseUrl(),
                "authentication",
                Map.of("username", "user", "password", "old"))));
    return exporter;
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

  private static MappingBuilder authorized(final MappingBuilder request, final String password) {
    return request.withHeader("Authorization", equalTo(basic(password)));
  }

  private static String basic(final String password) {
    return "Basic "
        + Base64.getEncoder().encodeToString(("user:" + password).getBytes(StandardCharsets.UTF_8));
  }
}
