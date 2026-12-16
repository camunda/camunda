/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.application.commons.pt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.atomix.cluster.BrokerMemberId;
import io.camunda.application.initializers.HealthConfigurationInitializer;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.cluster.SecondaryStorageReadiness;
import io.camunda.configuration.UnifiedConfiguration;
import io.camunda.zeebe.broker.SpringBrokerBridge;
import io.camunda.zeebe.broker.client.api.BrokerClusterState;
import io.camunda.zeebe.broker.client.api.BrokerTopologyManager;
import io.camunda.zeebe.broker.system.monitoring.BrokerHealthCheckService;
import io.camunda.zeebe.protocol.record.PartitionHealthStatus;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.ContextConfiguration;

@SpringBootTest(
    webEnvironment = WebEnvironment.RANDOM_PORT,
    classes = {
      PhysicalTenantLifecycleIT.TestConfig.class,
      PhysicalTenantLifecycleConfiguration.class,
      UnifiedConfiguration.class
    },
    properties = {
      "management.server.port=0",
      "management.health.defaults.enabled=false",
      "management.endpoint.health.cache.time-to-live=0s",
      "camunda.data.secondary-storage.type=none"
    })
@ContextConfiguration(initializers = HealthConfigurationInitializer.class)
@ActiveProfiles("broker")
class PhysicalTenantLifecycleIT {

  private static final String A = "example-tenant-a";
  private static final String B = "example-tenant-b";
  private static final String DETAILS = "/components/physicalTenants/details/";
  private final ObjectMapper mapper = new ObjectMapper();

  @LocalManagementPort private int port;
  @Autowired private AtomicReference<Set<String>> commandReadyTenants;

  @Test
  void shouldExposeTenantLifecycleOnlyInGeneralHealth() throws Exception {
    try (final var client = HttpClient.newHttpClient()) {
      // given
      final var initial = get(client, "");
      assertThat(initial.statusCode()).isEqualTo(200);
      final var health = mapper.readTree(initial.body());
      assertThat(health.at(DETAILS + A + "/state").asText()).isEqualTo("RUNNING");
      assertThat(health.at(DETAILS + B + "/state").asText()).isEqualTo("RUNNING");
      final var since = health.at(DETAILS + B + "/since").asText();
      assertThat(since).isNotBlank().isEqualTo(health.at(DETAILS + A + "/since").asText());

      // when
      commandReadyTenants.set(Set.of(A));

      // then
      final var degraded = get(client, "");
      assertThat(degraded.statusCode()).isEqualTo(200);
      final var body = mapper.readTree(degraded.body());
      assertThat(body.at("/status").asText()).isEqualTo("DEGRADED");
      final var tenant = body.at(DETAILS + B);
      assertThat(tenant.path("state").asText()).isEqualTo("RUNNING");
      assertThat(tenant.path("status").asText()).isEqualTo("DOWN");
      assertThat(tenant.path("since").asText()).isEqualTo(since);
      for (final var probe : List.of("/liveness", "/readiness", "/startup", "/status")) {
        final var response = get(client, probe);
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(mapper.readTree(response.body()).at("/status").asText()).isEqualTo("UP");
        assertThat(response.body()).doesNotContain("physicalTenants", A, B);
      }
      commandReadyTenants.set(Set.of());
      assertThat(get(client, "").statusCode()).isEqualTo(503);
      commandReadyTenants.set(Set.of(A, B));
      assertThat(mapper.readTree(get(client, "").body()).at("/status").asText()).isEqualTo("UP");
    }
  }

  private HttpResponse<String> get(final HttpClient client, final String group) throws Exception {
    return client.send(
        HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/actuator/health" + group))
            .build(),
        HttpResponse.BodyHandlers.ofString());
  }

  @Configuration(proxyBeanMethods = false)
  @EnableAutoConfiguration
  static class TestConfig {

    @Bean
    PhysicalTenantIds tenantIds() {
      return () -> Set.of(A, B);
    }

    @Bean
    AtomicReference<Set<String>> commandReadyTenants() {
      return new AtomicReference<>(Set.of(A, B));
    }

    @Bean
    SecondaryStorageReadiness storageReadiness() {
      return SecondaryStorageReadiness.ALWAYS_READY;
    }

    @Bean
    SpringBrokerBridge brokerBridge() {
      final var bridge = new SpringBrokerBridge();
      final var service = mock(BrokerHealthCheckService.class);
      when(service.isBrokerStarted()).thenReturn(true);
      bridge.registerBrokerHealthCheckServiceSupplier(() -> service);
      return bridge;
    }

    @Bean
    BrokerTopologyManager topologyManager(final AtomicReference<Set<String>> commandReadyTenants) {
      final var manager = mock(BrokerTopologyManager.class);
      for (final var tenantId : List.of(A, B)) {
        final var topology = mock(BrokerClusterState.class);
        final var leader = BrokerMemberId.from(0);
        when(topology.getBrokers()).thenReturn(List.of(leader));
        when(topology.getPartitions()).thenReturn(List.of(1));
        when(topology.getLeaderForPartition(1)).thenReturn(leader);
        when(topology.getPartitionHealth(leader, 1))
            .thenAnswer(
                invocation ->
                    commandReadyTenants.get().contains(tenantId)
                        ? PartitionHealthStatus.HEALTHY
                        : PartitionHealthStatus.UNHEALTHY);
        when(manager.getTopology(tenantId)).thenReturn(topology);
      }
      return manager;
    }

    @Bean
    HealthIndicator brokerReady() {
      return () -> Health.up().build();
    }

    @Bean
    HealthIndicator nodeIdProviderReady() {
      return () -> Health.up().build();
    }

    @Bean
    HealthIndicator brokerStartup() {
      return () -> Health.up().build();
    }

    @Bean
    HealthIndicator brokerStatus() {
      return () -> Health.up().build();
    }
  }
}
