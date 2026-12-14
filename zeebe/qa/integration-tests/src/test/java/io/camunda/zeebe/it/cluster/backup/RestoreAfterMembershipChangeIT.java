/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;

import io.atomix.cluster.MemberId;
import io.camunda.client.CamundaClient;
import io.camunda.configuration.Backup;
import io.camunda.configuration.Camunda;
import io.camunda.management.backups.BackupInfo;
import io.camunda.management.backups.StateCode;
import io.camunda.management.backups.TakeBackupRuntimeResponse;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.backup.BackupStoreCfg;
import io.camunda.zeebe.broker.system.configuration.backup.FilesystemBackupStoreConfig;
import io.camunda.zeebe.it.util.ZeebeResourcesHelper;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestRestoreApp;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import io.camunda.zeebe.test.util.junit.RegressionTest;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A backup can hold a partition membership change in its log. The restore puts the data on the
 * members of the static configuration. If Raft uses the members from the log instead, a partition
 * can lose its leader after the restore. These tests make sure that the restored cluster becomes
 * healthy. See https://github.com/camunda/camunda/issues/60088.
 */
@ZeebeIntegration
final class RestoreAfterMembershipChangeIT {

  private static final int PARTITIONS_COUNT = 3;
  private static final long BACKUP_ID = 11;
  private static final String PROCESS_ID = "restore-after-membership-change";
  private static final String JOB_TYPE = "restore-after-membership-change-job";
  private static final Duration RESTORED_CLUSTER_TIMEOUT = Duration.ofMinutes(2);

  @TempDir private Path backupDir;
  @TempDir private Path dataRoot;

  @RegressionTest("https://github.com/camunda/camunda/issues/60088")
  void shouldRestoreWhenLogMembershipExcludesAMember() throws IOException {
    // given
    final List<Long> instanceKeys;
    try (final var cluster = buildCluster(3, 3).start().awaitCompleteTopology()) {
      instanceKeys = createInstances(cluster);
      leavePartition(cluster, 2, 1);
      takeBackup(cluster);
    }

    // when
    restoreOnEveryNode(3, 3);

    // then
    try (final var restored = buildCluster(3, 3).start()) {
      assertRestored(restored, 3, 3, instanceKeys);
    }
  }

  @RegressionTest("https://github.com/camunda/camunda/issues/60088")
  void shouldRestoreIntoASmallerCluster() throws IOException {
    // given
    final List<Long> instanceKeys;
    try (final var cluster = buildCluster(4, 4).start().awaitCompleteTopology()) {
      instanceKeys = createInstances(cluster);
      leavePartition(cluster, 0, 1);
      takeBackup(cluster);
    }

    // when
    restoreOnEveryNode(3, 3);

    // then
    try (final var restored = buildCluster(3, 3).start()) {
      assertRestored(restored, 3, 3, instanceKeys);
    }
  }

  @Test
  void shouldRestoreWithoutMembershipChange() throws IOException {
    // given
    final List<Long> instanceKeys;
    try (final var cluster = buildCluster(3, 3).start().awaitCompleteTopology()) {
      instanceKeys = createInstances(cluster);
      takeBackup(cluster);
    }

    // when
    restoreOnEveryNode(3, 3);

    // then
    try (final var restored = buildCluster(3, 3).start()) {
      assertRestored(restored, 3, 3, instanceKeys);
    }
  }

  private static List<Long> createInstances(final TestCluster cluster) {
    try (final var client = cluster.newClientBuilder().build()) {
      return deployAndCreateInstancesOnEveryPartition(
          client, PROCESS_ID, JOB_TYPE, PARTITIONS_COUNT);
    }
  }

  private static List<Long> deployAndCreateInstancesOnEveryPartition(
      final CamundaClient client,
      final String processId,
      final String jobType,
      final int partitionsCount) {
    final var process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask("task", t -> t.zeebeJobType(jobType))
            .endEvent()
            .done();
    final var deploymentKey =
        client
            .newDeployResourceCommand()
            .addProcessModel(process, "process.bpmn")
            .send()
            .join()
            .getKey();
    new ZeebeResourcesHelper(client).waitUntilDeploymentIsDone(deploymentKey);
    final List<Long> processInstanceKeys = new ArrayList<>();
    Awaitility.await("every partition has at least one process instance with a pending job")
        .timeout(Duration.ofSeconds(60))
        // a partition can reject the command until it receives the deployment
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              processInstanceKeys.add(
                  client
                      .newCreateInstanceCommand()
                      .bpmnProcessId(processId)
                      .latestVersion()
                      .send()
                      .join()
                      .getProcessInstanceKey());
              assertThat(
                      processInstanceKeys.stream()
                          .map(Protocol::decodePartitionId)
                          .collect(Collectors.toSet()))
                  .containsExactlyInAnyOrderElementsOf(
                      IntStream.rangeClosed(1, partitionsCount).boxed().toList());
            });
    return processInstanceKeys;
  }

  private static void awaitJobsOfInstancesActivatable(
      final CamundaClient client, final String jobType, final List<Long> processInstanceKeys) {
    final Set<Long> activatedInstanceKeys = new HashSet<>();
    Awaitility.await("the jobs of the restored instances can be activated")
        .timeout(Duration.ofSeconds(60))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              client
                  .newActivateJobsCommand()
                  .jobType(jobType)
                  .maxJobsToActivate(1000)
                  .send()
                  .join()
                  .getJobs()
                  .forEach(job -> activatedInstanceKeys.add(job.getProcessInstanceKey()));
              assertThat(activatedInstanceKeys).containsAll(processInstanceKeys);
            });
  }

  private static void leavePartition(
      final TestCluster cluster, final int brokerId, final int partitionId) {
    final var response =
        ClusterActuator.of(cluster.availableGateway()).leavePartition(brokerId, partitionId);
    Awaitility.await("broker %d leaves partition %d".formatted(brokerId, partitionId))
        .timeout(Duration.ofMinutes(1))
        .untilAsserted(
            () -> ClusterActuatorAssert.assertThat(cluster).hasCompletedChanges(response));
  }

  private static void assertRestored(
      final TestCluster cluster,
      final int brokersCount,
      final int replicationFactor,
      final List<Long> instanceKeys) {
    cluster.awaitCompleteTopology(
        brokersCount, PARTITIONS_COUNT, replicationFactor, RESTORED_CLUSTER_TIMEOUT);
    cluster.await(TestHealthProbe.READY, RESTORED_CLUSTER_TIMEOUT);
    try (final var client = cluster.newClientBuilder().build()) {
      awaitJobsOfInstancesActivatable(client, JOB_TYPE, instanceKeys);
    }
  }

  private void restoreOnEveryNode(final int brokersCount, final int replicationFactor)
      throws IOException {
    for (int nodeId = 0; nodeId < brokersCount; nodeId++) {
      final var dataDirectory = dataDirectoryOf(MemberId.from(String.valueOf(nodeId)));
      Files.createDirectories(dataDirectory);
      FileUtil.deleteFolderContents(dataDirectory);
      final var id = nodeId;
      try (final var app =
          new TestRestoreApp()
              .withConfig(
                  config -> {
                    config.getCluster().setNodeId(id);
                    config.getCluster().setSize(brokersCount);
                    config.getCluster().setReplicationFactor(replicationFactor);
                    config.getCluster().setPartitionCount(PARTITIONS_COUNT);
                    config.getData().getPrimaryStorage().setDirectory(dataDirectory.toString());
                    configureBackup(config);
                  })
              .withBackupId(BACKUP_ID)) {
        assertThatNoException().describedAs("restore on node %d", id).isThrownBy(app::start);
      }
    }
  }

  private TestCluster buildCluster(final int brokersCount, final int replicationFactor) {
    return TestCluster.builder()
        .withBrokersCount(brokersCount)
        .withPartitionsCount(PARTITIONS_COUNT)
        .withReplicationFactor(replicationFactor)
        .withEmbeddedGateway(true)
        .withBrokerConfig(
            (memberId, broker) ->
                broker.withBrokerConfig(
                    cfg -> {
                      cfg.getData().setDirectory(dataDirectoryOf(memberId).toString());
                      configureBackup(cfg);
                    }))
        .build();
  }

  private Path dataDirectoryOf(final MemberId memberId) {
    return dataRoot.resolve("node-" + memberId.id());
  }

  private void configureBackup(final Camunda config) {
    final var backup = config.getData().getBackup();
    backup.setStore(Backup.BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir.toAbsolutePath().toString());
  }

  // The brokers read the backup store from the broker configuration. The restore app reads it
  // from the unified configuration.
  private void configureBackup(final BrokerCfg config) {
    final var backup = config.getData().getBackup();
    backup.setStore(BackupStoreCfg.BackupStoreType.FILESYSTEM);
    final var filesystem = new FilesystemBackupStoreConfig();
    filesystem.setBasePath(backupDir.toAbsolutePath().toString());
    backup.setFilesystem(filesystem);
  }

  private static void takeBackup(final TestCluster cluster) {
    final var actuator = BackupActuator.of(cluster.availableGateway());
    assertThat(actuator.take(BACKUP_ID)).isInstanceOf(TakeBackupRuntimeResponse.class);
    Awaitility.await("until a backup exists with the given ID")
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions() // 404 NOT_FOUND throws exception
        .untilAsserted(
            () ->
                assertThat(actuator.status(BACKUP_ID))
                    .extracting(BackupInfo::getBackupId, BackupInfo::getState)
                    .containsExactly(BACKUP_ID, StateCode.COMPLETED));
  }
}
