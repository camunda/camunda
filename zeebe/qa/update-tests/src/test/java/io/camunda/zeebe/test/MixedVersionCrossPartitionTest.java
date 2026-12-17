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
import static io.camunda.container.ClusterHelper.currentVersion;
import static io.camunda.container.ClusterHelper.newClient;
import static io.camunda.container.ClusterHelper.updateBroker;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.PartitionBrokerRole;
import io.camunda.client.api.response.PartitionInfo;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.container.cluster.BrokerNode;
import io.camunda.container.cluster.CamundaCluster;
import io.camunda.container.volume.CamundaVolume;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.test.util.asserts.TopologyAssert;
import io.camunda.zeebe.test.util.junit.CachedTestResultsExtension;
import io.camunda.zeebe.test.util.testcontainers.ContainerLogsDumper;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Verifies that brokers of two adjacent versions can exchange inter-partition commands while a
 * rolling update is in progress, and that a broker of the new version replays a log written by the
 * old version.
 *
 * <p>Every broker leads exactly one partition (three brokers, three partitions, replication factor
 * one), so updating a single broker puts old and new partition leaders side by side. Deployment
 * distribution, message subscription opening/correlation (including the synchronous correlate API,
 * which writes {@code MessageCorrelation:CORRELATING}) and signal broadcasts then travel in both
 * directions between the old and the new version.
 */
@Tag("container")
final class MixedVersionCrossPartitionTest {

  private static final int PARTITION_COUNT = 3;
  private static final int BROKER_COUNT = 3;
  private static final int INSTANCES_PER_ROUND = 3 * PARTITION_COUNT;
  private static final String MESSAGE = "cross-partition-message";
  private static final String MESSAGE_PROCESS = "message-process";
  private static final String SIGNAL_PROCESS = "signal-process";
  private static final String AFTER_MESSAGE_JOB = "after-message";
  private static final String AFTER_SIGNAL_JOB = "after-signal";

  private static List<Arguments> cachedVersionMatrix;

  @SuppressWarnings("unused")
  @RegisterExtension()
  private static final CachedTestResultsExtension CACHED_TEST_RESULTS_EXTENSION =
      new CachedTestResultsExtension(
          Optional.ofNullable(System.getenv("ZEEBE_CI_CHECK_VERSION_COMPATIBILITY_REPORT"))
              .map(Path::of)
              .orElse(null));

  private final CamundaCluster cluster =
      CamundaCluster.builder()
          .withEmbeddedGateway(true)
          .withBrokersCount(BROKER_COUNT)
          .withPartitionsCount(PARTITION_COUNT)
          .withReplicationFactor(1)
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

  static Stream<Arguments> versionMatrix() {
    if (cachedVersionMatrix == null) {
      cachedVersionMatrix =
          VersionCompatibilityMatrix.auto(MixedVersionCrossPartitionTest.class).toList();
    }
    return cachedVersionMatrix.stream();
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

  @ParameterizedTest(name = "from {0} to {1}", allowZeroInvocations = true)
  @MethodSource("versionMatrix")
  void shouldExchangeCrossPartitionCommandsBetweenVersions(final String from, final String to) {
    // given - a cluster on the old version with cross-partition work already in its logs
    cluster.getBrokers().forEach((id, broker) -> setVersion(broker, id, from));
    cluster.start();
    try (final var client = newClient(cluster.getAvailableGateway())) {
      awaitCompleteTopology(client);
      deployProcesses(client);
      assertCrossPartitionRoundSucceeds(client);
    }

    // when - one broker is updated, so it replays the old log and leads next to old leaders
    final var updatedBrokerId = 0;
    restartWithVersion(updatedBrokerId, to);

    // then - commands flow between old and new partition leaders in both directions
    try (final var client = newClient(cluster.getAvailableGateway())) {
      assertMixedLeadership(client, from, to);
      deployProcesses(client);
      assertCrossPartitionRoundSucceeds(client);
    }

    // when - the remaining brokers are updated as well
    for (int id = 1; id < BROKER_COUNT; id++) {
      restartWithVersion(id, to);
    }

    // then
    try (final var client = newClient(cluster.getAvailableGateway())) {
      deployProcesses(client);
      assertCrossPartitionRoundSucceeds(client);
    }
  }

  private void setVersion(final BrokerNode<?> broker, final int id, final String version) {
    updateBroker(broker, id, version);
    // updateBroker pins the cluster layout of pre-8.8 images to a single partition
    broker
        .withEnv("ZEEBE_BROKER_CLUSTER_PARTITIONSCOUNT", String.valueOf(PARTITION_COUNT))
        .withEnv("ZEEBE_BROKER_CLUSTER_REPLICATIONFACTOR", "1")
        .withEnv("ZEEBE_BROKER_CLUSTER_CLUSTERSIZE", String.valueOf(BROKER_COUNT));
  }

  private void restartWithVersion(final int brokerId, final String version) {
    final BrokerNode<?> broker = cluster.getBrokers().get(brokerId);
    broker.stop();
    setVersion(broker, brokerId, version);
    broker.start();
    try (final var client = newClient(cluster.getAvailableGateway())) {
      awaitCompleteTopology(client);
    }
  }

  private void awaitCompleteTopology(final CamundaClient client) {
    Awaitility.await("topology is complete")
        .atMost(Duration.ofMinutes(2))
        .pollInterval(Duration.ofMillis(200))
        .ignoreExceptions()
        .untilAsserted(
            () ->
                TopologyAssert.assertThat(client.newTopologyRequest().send().join())
                    .isComplete(BROKER_COUNT, PARTITION_COUNT, 1));
  }

  private void assertMixedLeadership(
      final CamundaClient client, final String from, final String to) {
    final var leaderVersions =
        client.newTopologyRequest().send().join().getBrokers().stream()
            .filter(MixedVersionCrossPartitionTest::leadsAnyPartition)
            .map(BrokerInfo::getVersion)
            .collect(Collectors.toSet());
    assertThat(leaderVersions)
        .as("partition leaders run both the old and the new version")
        .containsExactlyInAnyOrder(resolve(from), resolve(to));
  }

  private static boolean leadsAnyPartition(final BrokerInfo broker) {
    return broker.getPartitions().stream()
        .map(PartitionInfo::getRole)
        .anyMatch(PartitionBrokerRole.LEADER::equals);
  }

  private static String resolve(final String version) {
    return "CURRENT".equals(version) ? currentVersion() : version;
  }

  private void deployProcesses(final CamundaClient client) {
    // a process id unique to this round makes sure the deployment is distributed again, instead of
    // being rejected as a duplicate of an earlier round
    final var probeProcessId = "probe-" + UUID.randomUUID();
    client
        .newDeployResourceCommand()
        .addProcessModel(messageProcess(), "message-process.bpmn")
        .addProcessModel(signalProcess(), "signal-process.bpmn")
        .addProcessModel(
            Bpmn.createExecutableProcess(probeProcessId).startEvent().endEvent().done(),
            "probe-process.bpmn")
        .send()
        .join();

    Awaitility.await("deployment is distributed to all partitions")
        .atMost(Duration.ofMinutes(1))
        .pollInterval(Duration.ofMillis(200))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final Set<Integer> partitions = new HashSet<>();
              for (int i = 0; i < 3 * PARTITION_COUNT && partitions.size() < PARTITION_COUNT; i++) {
                partitions.add(
                    Protocol.decodePartitionId(createInstance(client, probeProcessId, Map.of())));
              }
              assertThat(partitions).hasSize(PARTITION_COUNT);
            });
  }

  private void assertCrossPartitionRoundSucceeds(final CamundaClient client) {
    final var signalName = "signal-" + UUID.randomUUID();
    final Map<String, Long> messageInstances = new ConcurrentHashMap<>();
    final Set<Long> signalInstances = ConcurrentHashMap.newKeySet();

    IntStream.range(0, INSTANCES_PER_ROUND)
        .forEach(
            i -> {
              final var key = "key-" + UUID.randomUUID();
              messageInstances.put(
                  key, createInstance(client, MESSAGE_PROCESS, Map.of("key", key)));
              signalInstances.add(
                  createInstance(client, SIGNAL_PROCESS, Map.of("signalName", signalName)));
            });

    // the message subscriptions are opened on the partitions owning the correlation keys
    final var keys = List.copyOf(messageInstances.keySet());
    final var half = keys.size() / 2;
    keys.subList(0, half).forEach(key -> correlateSynchronously(client, key, messageInstances));
    keys.subList(half, keys.size())
        .forEach(
            key ->
                client
                    .newPublishMessageCommand()
                    .messageName(MESSAGE)
                    .correlationKey(key)
                    .timeToLive(Duration.ofMinutes(5))
                    .send()
                    .join());

    // a broadcast signal is distributed to every partition; rebroadcast in the same polling loop
    // so an instance whose subscription was not yet open on the first broadcast still progresses
    final Set<Long> signalledInstances = ConcurrentHashMap.newKeySet();
    Awaitility.await("all signal instances reach the job " + AFTER_SIGNAL_JOB)
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(500))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              if (!signalledInstances.containsAll(signalInstances)) {
                client.newBroadcastSignalCommand().signalName(signalName).send().join();
              }
              activateAndCompleteJobs(client, AFTER_SIGNAL_JOB, signalledInstances);
              assertThat(signalledInstances).containsAll(signalInstances);
            });

    assertJobsActivated(client, AFTER_MESSAGE_JOB, Set.copyOf(messageInstances.values()));
  }

  private void correlateSynchronously(
      final CamundaClient client, final String key, final Map<String, Long> messageInstances) {
    // retry until the subscription was opened on the message partition
    final var response =
        Awaitility.await("message is correlated with key " + key)
            .atMost(Duration.ofSeconds(30))
            .pollInterval(Duration.ofMillis(200))
            .ignoreExceptions()
            .until(
                () ->
                    client
                        .newCorrelateMessageCommand()
                        .messageName(MESSAGE)
                        .correlationKey(key)
                        .send()
                        .join(),
                r -> r != null);
    assertThat(response.getProcessInstanceKey())
        .as("message with key %s correlates to its own instance", key)
        .isEqualTo(messageInstances.get(key));
  }

  private void assertJobsActivated(
      final CamundaClient client, final String jobType, final Set<Long> expectedInstances) {
    final Set<Long> completedInstances = ConcurrentHashMap.newKeySet();
    Awaitility.await("all instances reach the job " + jobType)
        .atMost(Duration.ofSeconds(60))
        .pollInterval(Duration.ofMillis(200))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              activateAndCompleteJobs(client, jobType, completedInstances);
              assertThat(completedInstances).containsAll(expectedInstances);
            });
  }

  private static void activateAndCompleteJobs(
      final CamundaClient client, final String jobType, final Set<Long> completedInstances) {
    client
        .newActivateJobsCommand()
        .jobType(jobType)
        .maxJobsToActivate(INSTANCES_PER_ROUND)
        .requestTimeout(Duration.ofSeconds(1))
        .send()
        .join()
        .getJobs()
        .forEach(
            job -> {
              client.newCompleteCommand(job.getKey()).send().join();
              completedInstances.add(job.getProcessInstanceKey());
            });
  }

  private static long createInstance(
      final CamundaClient client, final String processId, final Map<String, Object> variables) {
    return client
        .newCreateInstanceCommand()
        .bpmnProcessId(processId)
        .latestVersion()
        .variables(variables)
        .send()
        .join()
        .getProcessInstanceKey();
  }

  private static BpmnModelInstance messageProcess() {
    return Bpmn.createExecutableProcess(MESSAGE_PROCESS)
        .startEvent()
        .intermediateCatchEvent(
            "catch", c -> c.message(m -> m.name(MESSAGE).zeebeCorrelationKeyExpression("key")))
        .serviceTask(AFTER_MESSAGE_JOB, t -> t.zeebeJobType(AFTER_MESSAGE_JOB))
        .endEvent()
        .done();
  }

  private static BpmnModelInstance signalProcess() {
    return Bpmn.createExecutableProcess(SIGNAL_PROCESS)
        .startEvent()
        .intermediateCatchEvent("signal", c -> c.signal(s -> s.nameExpression("signalName")))
        .serviceTask(AFTER_SIGNAL_JOB, t -> t.zeebeJobType(AFTER_SIGNAL_JOB))
        .endEvent()
        .done();
  }
}
