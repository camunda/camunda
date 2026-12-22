/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test;

import static io.camunda.application.commons.security.CamundaSecurityConfiguration.AUTHORIZATION_CHECKS_ENV_VAR;
import static io.camunda.application.commons.security.CamundaSecurityConfiguration.UNPROTECTED_API_ENV_VAR;
import static io.camunda.container.ClusterHelper.configureBroker;
import static io.camunda.container.ClusterHelper.createProcessInstance;
import static io.camunda.container.ClusterHelper.currentVersion;
import static io.camunda.container.ClusterHelper.deployProcess;
import static io.camunda.container.ClusterHelper.newClient;
import static io.camunda.container.ClusterHelper.updateBroker;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.client.CamundaClient;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.container.cluster.BrokerNode;
import io.camunda.container.cluster.CamundaCluster;
import io.camunda.container.cluster.GatewayNode;
import io.camunda.container.volume.CamundaVolume;
import io.camunda.zeebe.test.util.asserts.TopologyAssert;
import io.camunda.zeebe.test.util.testcontainers.ContainerLogsDumper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedList;
import java.util.stream.Stream;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Rolls a cluster from the previous minor to the current version, and turns the system partition on
 * for each broker as it moves to the current version. The previous minor doesn't know the system
 * partition, so a broker can only get it once it runs the current version.
 *
 * <p>The system partition has a replica on every broker. Until most brokers run the current
 * version, it has no leader. An updated broker must still start, become ready, and take its
 * partitions back in that time. So neither the system partition nor the check of the cluster
 * behavior may wait for a leader of the system partition.
 */
@Tag("container")
final class RollingUpdateWithSystemPartitionTest {

  private static final String SYSTEM_PARTITION_HEALTH = "Partition-_system-0";
  private static final Duration HTTP_TIMEOUT = Duration.ofSeconds(10);
  private static final HttpClient HTTP_CLIENT =
      HttpClient.newBuilder().connectTimeout(HTTP_TIMEOUT).build();
  private static final ObjectMapper MAPPER = new ObjectMapper();

  private final CamundaCluster cluster =
      CamundaCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(3)
          .withPartitionsCount(1)
          .withReplicationFactor(3)
          .withNodeConfig(
              node ->
                  node.withUnifiedConfig(
                          cfg -> {
                            cfg.getSystem().getUpgrade().setEnableVersionCheck(false);
                            cfg.getData().getSecondaryStorage().setType(SecondaryStorageType.none);
                          })
                      .withEnv(UNPROTECTED_API_ENV_VAR, "true")
                      .withEnv(AUTHORIZATION_CHECKS_ENV_VAR, "false"))
          .build();

  @SuppressWarnings("unused")
  @RegisterExtension
  private final ContainerLogsDumper logsPrinter = new ContainerLogsDumper(cluster::getNodes);

  private final Collection<CamundaVolume> volumes = new LinkedList<>();

  static Stream<Arguments> fromPreviousMinor() {
    return VersionCompatibilityMatrix.useUncached().fromPreviousMinorToCurrent();
  }

  @BeforeEach
  void setup() {
    final var initialContactPoints =
        cluster.getBrokers().values().stream().map(BrokerNode::getInternalClusterAddress).toList();
    cluster
        .getBrokers()
        .values()
        .forEach(broker -> configureBroker(broker, initialContactPoints, volumes));
  }

  @AfterEach
  void tearDown() {
    cluster.stop();
    CloseHelper.closeAll(volumes);
    volumes.clear();
  }

  @AfterAll
  static void closeHttpClient() {
    HTTP_CLIENT.close();
  }

  @ParameterizedTest(name = "from {0} to {1}", allowZeroInvocations = true)
  @MethodSource("fromPreviousMinor")
  void shouldRollToTheSystemPartition(final String from, final String to) throws Exception {
    // given
    cluster.getBrokers().forEach((id, broker) -> updateBroker(broker, id, from));
    cluster.start();

    GatewayNode<?> availableGateway = cluster.getGateways().get("0");
    try (final var client = newClient(availableGateway)) {
      deployProcess(client);
    }

    // when
    for (int i = cluster.getBrokers().size() - 1; i >= 0; i--) {
      try (final CamundaClient client = newClient(availableGateway)) {
        final var brokerId = i;
        final BrokerNode<?> broker = cluster.getBrokers().get(i);
        broker.stop();

        Awaitility.await("broker is removed from topology")
            .atMost(Duration.ofSeconds(120))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> assertTopologyDoesNotContainBroker(client, brokerId));

        updateBroker(broker, brokerId, to);
        broker.withUnifiedConfig(cfg -> cfg.getCluster().getSystemPartition().setEnabled(true));
        broker.start();

        assertThat(systemPartitionStatus(broker))
            .as("broker %d runs a replica of the system partition", brokerId)
            .isNotNull();
        Awaitility.await("updated broker is added to topology")
            .atMost(Duration.ofSeconds(120))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(() -> assertTopologyContainsUpdatedBroker(client, brokerId));

        availableGateway = cluster.getGateways().get(String.valueOf(i));
      }
    }

    // then
    Awaitility.await("the system partition is healthy on every broker")
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () ->
                assertThat(cluster.getBrokers().values())
                    .allSatisfy(
                        broker -> assertThat(systemPartitionStatus(broker)).isEqualTo("HEALTHY")));

    try (final var client = newClient(availableGateway)) {
      assertThat(createProcessInstance(client)).isPositive();
    }
  }

  private String systemPartitionStatus(final BrokerNode<?> broker)
      throws IOException, InterruptedException {
    final var request =
        HttpRequest.newBuilder(
                URI.create("http://" + broker.getExternalMonitoringAddress() + "/actuator/health"))
            .timeout(HTTP_TIMEOUT)
            .build();
    final var health = MAPPER.readTree(HTTP_CLIENT.send(request, BodyHandlers.ofString()).body());
    return health
        .path("components")
        .path("brokerStatus")
        .path("details")
        .path(SYSTEM_PARTITION_HEALTH)
        .path("status")
        .asText(null);
  }

  private void assertTopologyContainsUpdatedBroker(final CamundaClient client, final int brokerId) {
    final var topology = client.newTopologyRequest().send().join();
    TopologyAssert.assertThat(topology)
        .as("the topology contains all the brokers")
        .isComplete(
            cluster.getBrokers().size(),
            cluster.getPartitionsCount(),
            cluster.getReplicationFactor())
        .as("the topology contains the updated broker")
        .hasBrokerSatisfying(
            brokerInfo -> {
              assertThat(brokerInfo.getMemberId())
                  .as("the broker's member ID")
                  .isEqualTo(String.valueOf(brokerId));
              assertThat(brokerInfo.getVersion())
                  .as("the broker's version")
                  .isEqualTo(currentVersion());
            });
  }

  private void assertTopologyDoesNotContainBroker(final CamundaClient client, final int brokerId) {
    final var topology = client.newTopologyRequest().send().join();
    TopologyAssert.assertThat(topology)
        .as("the topology does not contain broker %d", brokerId)
        .doesNotContainBroker(brokerId)
        .hasLeaderForEachPartition(cluster.getPartitionsCount())
        .hasExpectedReplicasCount(cluster.getPartitionsCount(), cluster.getBrokers().size() - 1);
  }
}
