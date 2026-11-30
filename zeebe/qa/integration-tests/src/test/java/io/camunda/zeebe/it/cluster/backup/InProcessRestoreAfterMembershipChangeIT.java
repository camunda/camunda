/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.backup;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.BrokerInfo;
import io.camunda.client.api.response.PartitionBrokerRole;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup.BackupStoreType;
import io.camunda.management.backups.BackupInfo;
import io.camunda.management.backups.StateCode;
import io.camunda.management.backups.TakeBackupRuntimeResponse;
import io.camunda.zeebe.management.cluster.PlannedOperationsResponse;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.qa.util.topology.ClusterActuatorAssert;
import io.camunda.zeebe.test.util.junit.RegressionTest;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.stream.Collectors;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The in-process restore puts the backup on the partition members of the live topology. The log in
 * the backup can hold a configuration entry with other members. This test makes sure that Raft uses
 * the live members after the restore. Else a live member stays inactive, and the topology and Raft
 * disagree. See https://github.com/camunda/camunda/issues/60088.
 */
@Timeout(600)
@ZeebeIntegration
final class InProcessRestoreAfterMembershipChangeIT {

  private static final int BROKERS_COUNT = 3;
  private static final int PARTITIONS_COUNT = 1;
  private static final int PARTITION_ID = 1;
  private static final long BACKUP_ID = 61;
  private static final String PROCESS_ID = "in-process-restore-after-membership-change";
  private static final String JOB_TYPE = "in-process-restore-after-membership-change-job";

  @TempDir private static Path backupDir;

  @TestZeebe
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(BROKERS_COUNT)
          .withPartitionsCount(PARTITIONS_COUNT)
          .withReplicationFactor(BROKERS_COUNT)
          .withEmbeddedGateway(true)
          .withBrokerConfig(broker -> configureBackupStore(broker.unifiedConfig()))
          .build();

  @RegressionTest("https://github.com/camunda/camunda/issues/60088")
  void shouldUseTheLiveMembersWhenTheBackupHoldsOtherMembers() {
    try (final var client = cluster.newClientBuilder().build()) {
      // given
      final var actuator = ClusterActuator.of(cluster.availableGateway());
      final var instanceKeys =
          InProcessRestoreTestUtil.deployAndCreateInstancesOnEveryPartition(
              client, PROCESS_ID, JOB_TYPE, PARTITIONS_COUNT);
      // The log of the backup holds the configuration entry of this change: members 0 and 1
      awaitChange(actuator, actuator.leavePartition(2, PARTITION_ID));
      takeBackup(BackupActuator.of(cluster.availableGateway()));
      // The live topology now differs from the members in the log of the backup
      awaitChange(actuator, actuator.joinPartition(2, PARTITION_ID, 1));
      awaitChange(actuator, InProcessRestoreTestUtil.changeMode(client, "RECOVERING", false));
      // Else the gateway can still show the Raft roles from before the restore
      Awaitility.await("the recovering brokers report no active Raft role")
          .atMost(Duration.ofMinutes(1))
          .ignoreExceptions()
          .untilAsserted(() -> assertThat(raftMembers(client)).isEmpty());

      // when
      final var restoreChangeId = InProcessRestoreTestUtil.triggerRestore(client, BACKUP_ID);

      // then
      awaitRaftMembersEqualTopologyMembers(client, actuator, Set.of("0", "1", "2"));
      awaitChange(actuator, restoreChangeId);
      InProcessRestoreTestUtil.awaitJobsOfInstancesActivatable(client, JOB_TYPE, instanceKeys);

      // A membership change needs Raft members that agree with the topology
      awaitChange(actuator, actuator.leavePartition(0, PARTITION_ID));
      awaitRaftMembersEqualTopologyMembers(client, actuator, Set.of("1", "2"));
    }
  }

  private static void awaitRaftMembersEqualTopologyMembers(
      final CamundaClient client,
      final ClusterActuator actuator,
      final Set<String> expectedMembers) {
    Awaitility.await("the Raft members of partition %d equal the topology".formatted(PARTITION_ID))
        .atMost(Duration.ofMinutes(2))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var topologyMembers = topologyMembers(actuator);
              assertThat(topologyMembers)
                  .describedAs("the topology members of partition %d", PARTITION_ID)
                  .isEqualTo(expectedMembers);
              assertThat(raftMembers(client))
                  .describedAs("the brokers with an active Raft role in partition %d", PARTITION_ID)
                  .isEqualTo(topologyMembers);
            });
  }

  /** The members of the partition in the live topology of the cluster. */
  private static Set<String> topologyMembers(final ClusterActuator actuator) {
    return actuator.getTopology().getBrokers().stream()
        .filter(
            broker ->
                broker.getPartitions().stream()
                    .anyMatch(partition -> partition.getId() == PARTITION_ID))
        .map(broker -> broker.getId().toString())
        .collect(Collectors.toSet());
  }

  /**
   * The brokers with an active Raft role in the partition. A broker outside the Raft configuration
   * stays inactive, so this set shows the Raft members.
   */
  private static Set<String> raftMembers(final CamundaClient client) {
    return client.newTopologyRequest().send().join().getBrokers().stream()
        .filter(
            broker ->
                broker.getPartitions().stream()
                    .anyMatch(
                        partition ->
                            partition.getPartitionId() == PARTITION_ID
                                && (partition.getRole() == PartitionBrokerRole.LEADER
                                    || partition.getRole() == PartitionBrokerRole.FOLLOWER)))
        .map(BrokerInfo::getMemberId)
        .collect(Collectors.toSet());
  }

  private static void awaitChange(
      final ClusterActuator actuator, final PlannedOperationsResponse response) {
    awaitChange(actuator, response.getChangeId());
  }

  private static void awaitChange(final ClusterActuator actuator, final long changeId) {
    Awaitility.await("the cluster change %d completes".formatted(changeId))
        .atMost(Duration.ofMinutes(2))
        .ignoreExceptions() // the actuator can fail while a broker changes its mode
        .untilAsserted(
            () ->
                ClusterActuatorAssert.assertThat(actuator)
                    .hasCompletedChanges(changeId)
                    .doesNotHavePendingChanges());
  }

  /** Takes no snapshot first, so the log in the backup keeps the configuration entry. */
  private static void takeBackup(final BackupActuator actuator) {
    assertThat(actuator.take(BACKUP_ID)).isInstanceOf(TakeBackupRuntimeResponse.class);
    Awaitility.await("the backup %d completes".formatted(BACKUP_ID))
        .atMost(Duration.ofSeconds(60))
        .ignoreExceptions() // 404 NOT_FOUND until the backup exists
        .untilAsserted(
            () ->
                assertThat(actuator.status(BACKUP_ID))
                    .extracting(BackupInfo::getBackupId, BackupInfo::getState)
                    .containsExactly(BACKUP_ID, StateCode.COMPLETED));
  }

  private static void configureBackupStore(final Camunda cfg) {
    final var backup = cfg.getData().getPrimaryStorage().getBackup();
    backup.setStore(BackupStoreType.FILESYSTEM);
    backup.getFilesystem().setBasePath(backupDir.toAbsolutePath().toString());
  }
}
