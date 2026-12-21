/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.optimize.rest.security.csl;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.optimize.IgnoreDuringScan;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.apache.tomcat.util.buf.EncodedSolidusHandling;
import org.junit.jupiter.api.Test;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.tomcat.TomcatConnectorCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.config.annotation.web.configuration.WebSecurityCustomizer;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Boots a real embedded Tomcat with Spring Security, because MockMvc bypasses Tomcat's {@code
 * EncodedSolidusHandling} check. The firewall is the production bean from {@link
 * OptimizeCamundaSecurityConfig}; the connector setting mirrors {@code
 * OptimizeTomcatConfig#applyCommonConfiguration}, whose connectors need a keystore to be built
 * here. Same approach as the Orchestration Cluster's {@code EncodedSlashIntegrationTest}.
 */
@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = EncodedSlashIntegrationTest.TestConfig.class)
class EncodedSlashIntegrationTest {

  private static final String MEMBERS = "/api/admin/tenants/finance/groups/";

  @LocalServerPort private int port;

  @Test
  void shouldAddAndRemoveAGroupMemberWhoseIdHasSlashes() throws Exception {
    // given a Keycloak group path, encoded as the admin API expects it

    // when
    final HttpResponse<String> added = send("PUT", MEMBERS + "%2Ffinance%2Fadmins");
    final HttpResponse<String> removed = send("DELETE", MEMBERS + "%2Ffinance%2Fadmins");

    // then the id passes Tomcat and the firewall and reaches the controller decoded
    assertThat(added.statusCode()).isEqualTo(200);
    assertThat(added.body()).isEqualTo("/finance/admins");
    assertThat(removed.statusCode()).isEqualTo(200);
    assertThat(removed.body()).isEqualTo("/finance/admins");
  }

  @Test
  void shouldNotRouteAnEncodedDotDotToAnotherEndpoint() throws Exception {
    // when
    final HttpResponse<String> response =
        send("GET", "/api/admin/tenants/finance%2F..%2F..%2F..%2Fother");

    // then the encoded segment stays one segment and does not reach /api/other
    assertThat(response.body()).isNotEqualTo("other");
  }

  private HttpResponse<String> send(final String method, final String path) throws Exception {
    try (final HttpClient client = HttpClient.newHttpClient()) {
      final HttpRequest request =
          HttpRequest.newBuilder()
              .uri(URI.create("http://localhost:" + port + path))
              .method(method, HttpRequest.BodyPublishers.noBody())
              .build();
      return client.send(request, HttpResponse.BodyHandlers.ofString());
    }
  }

  // Main's component scan also sees the test classes in the integration tests: keep the fixture
  // out of it, or its catch-all chain breaks their security setup.
  @IgnoreDuringScan
  @SpringBootConfiguration
  @EnableAutoConfiguration
  @EnableWebSecurity
  static class TestConfig {

    @Bean
    TomcatConnectorCustomizer encodedSlashConnectorCustomizer() {
      return connector ->
          connector.setEncodedSolidusHandling(EncodedSolidusHandling.DECODE.getValue());
    }

    @Bean
    WebSecurityCustomizer encodedSlashFirewallCustomizer() {
      return new OptimizeCamundaSecurityConfig().encodedSlashFirewallCustomizer();
    }

    @Bean
    SecurityFilterChain permitAll(final HttpSecurity http) throws Exception {
      return http.authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
          .csrf(AbstractHttpConfigurer::disable)
          .build();
    }

    @Bean
    EchoController echoController() {
      return new EchoController();
    }
  }

  @IgnoreDuringScan
  @RestController
  static class EchoController {

    @PutMapping(MEMBERS + "{memberId}")
    String add(@PathVariable final String memberId) {
      return memberId;
    }

    @DeleteMapping(MEMBERS + "{memberId}")
    String remove(@PathVariable final String memberId) {
      return memberId;
    }

    @GetMapping("/api/other")
    String other() {
      return "other";
    }
  }
}
