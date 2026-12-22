/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering.dynamic;

import static io.camunda.zeebe.it.cluster.clustering.dynamic.Utils.DEFAULT_PROCESS_ID;
import static io.camunda.zeebe.it.cluster.clustering.dynamic.Utils.createInstanceOnAllPartitions;
import static io.camunda.zeebe.it.cluster.clustering.dynamic.Utils.createInstanceWithAJobOnAllPartitions;
import static io.camunda.zeebe.it.cluster.clustering.dynamic.Utils.deployProcessModel;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.assertj.core.api.Assertions.fail;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.sun.management.HotSpotDiagnosticMXBean.ThreadDumpFormat;
import io.atomix.cluster.MemberId;
import io.camunda.client.CamundaClient;
import io.camunda.client.api.response.CreateGroupResponse;
import io.camunda.client.api.search.enums.OwnerType;
import io.camunda.client.api.search.enums.PermissionType;
import io.camunda.client.api.search.enums.ResourceType;
import io.camunda.configuration.Camunda;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.configuration.data.primarystorage.PrimaryStorageBackup;
import io.camunda.configuration.data.primarystorage.backup.Filesystem;
import io.camunda.management.backups.StateCode;
import io.camunda.security.api.model.config.AuthenticationMethod;
import io.camunda.zeebe.broker.system.configuration.ConfigurationUtil;
import io.camunda.zeebe.it.util.AuthorizationsUtil;
import io.camunda.zeebe.it.util.ZeebeResourcesHelper;
import io.camunda.zeebe.management.cluster.ClusterConfigPatchRequest;
import io.camunda.zeebe.management.cluster.ClusterConfigPatchRequestPartitions;
import io.camunda.zeebe.management.cluster.MessageCorrelationHashMod;
import io.camunda.zeebe.management.cluster.PlannedOperationsResponse;
import io.camunda.zeebe.management.cluster.RequestHandlingAllPartitions;
import io.camunda.zeebe.management.cluster.RoutingState;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.AbstractStartEventBuilder;
import io.camunda.zeebe.model.bpmn.builder.ProcessBuilder;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.CommandDistributionIntent;
import io.camunda.zeebe.protocol.record.intent.DecisionEvaluationIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.qa.util.actuator.BackupActuator;
import io.camunda.zeebe.qa.util.actuator.ClusterActuator;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestRestoreApp;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@ZeebeIntegration
// Interrupt any test method hanging longer than 10 minutes so the remaining tests still run and
// the failure is attributed with a stack trace, instead of the CI job timing out with no test
// results at all (see https://github.com/camunda/camunda/issues/56666).
@Timeout(value = 10, unit = TimeUnit.MINUTES)
public class ScaleUpPartitionsTest {
  private static final Logger LOG = LoggerFactory.getLogger(ScaleUpPartitionsTest.class);

  private static final int PARTITIONS_COUNT = 3;
  private static final String JOB_TYPE = "job";
  private static final String PROCESS_ID = DEFAULT_PROCESS_ID;
  private static final MemberId MEMBER_0 = MemberId.from("0");
  // Restoring the three brokers takes seconds; keep the bound well inside the method timeout so a
  // broker that hangs is reported with a thread dump instead of the method timing out first.
  private static final Duration RESTORE_TIMEOUT = Duration.ofMinutes(2);
  @AutoClose CamundaClient camundaClient;
  private String decisionUsername;
  private String decisionPassword;
  private ClusterActuator clusterActuator;
  private BackupActuator backupActuator;

  @TestZeebe(autoStart = false, awaitCompleteTopology = false)
  private final TestCluster cluster;

  ScaleUpPartitionsTest(@TempDir final Path backupPath) {
    final var h2Url =
        "jdbc:h2:mem:scale-up-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;MODE=PostgreSQL";
    cluster =
        TestCluster.builder()
            .useRecordingExporter(true)
            .withEmbeddedGateway(true)
            .withBrokersCount(3)
            .withPartitionsCount(PARTITIONS_COUNT)
            .withReplicationFactor(3)
            .withBrokerConfig(
                b -> {
                  b.withSecondaryStorageType(SecondaryStorageType.rdbms);
                  b.withAuthenticationMethod(AuthenticationMethod.BASIC);
                  b.withAuthorizationsEnabled();
                  b.withUnifiedConfig(
                      cfg -> {
                        final var rdbms = cfg.getData().getSecondaryStorage().getRdbms();
                        rdbms.setUrl(h2Url);
                        rdbms.setUsername("sa");
                        rdbms.setPassword("");

                        final var backup = cfg.getData().getPrimaryStorage().getBackup();
                        backup.setStore(PrimaryStorageBackup.BackupStoreType.FILESYSTEM);
                        backup.getFilesystem().setBasePath(backupPath.toString());

                        final var membership = cfg.getCluster().getMembership();
                        membership.setSyncInterval(Duration.ofSeconds(1));
                        membership.setGossipInterval(Duration.ofMillis(500));

                        final var distribution = cfg.getProcessing().getEngine().getDistribution();
                        distribution.setMaxBackoffDuration(Duration.ofSeconds(1));
                        distribution.setRedistributionInterval(Duration.ofMillis(200));
                      });
                })
            .build();
  }

  @BeforeEach
  void createClient() {
    cluster.start();
    cluster.await(TestHealthProbe.READY);

    camundaClient = cluster.newClientBuilder().build();
    clusterActuator = ClusterActuator.of(cluster.availableGateway());
    backupActuator = BackupActuator.of(cluster.availableGateway());
    initializeIdentityState();
  }

  private void initializeIdentityState() {
    cluster.awaitHealthyTopology();
    decisionUsername = Strings.newRandomValidUsername();
    decisionPassword = "password";

    camundaClient
        .newCreateUserCommand()
        .username(decisionUsername)
        .password(decisionPassword)
        .name("Decision user")
        .email("decision-user@example.com")
        .send()
        .join();
    final var authorizationKey =
        camundaClient
            .newCreateAuthorizationCommand()
            .ownerId(decisionUsername)
            .ownerType(OwnerType.USER)
            .resourceId("*")
            .resourceType(ResourceType.DECISION_DEFINITION)
            .permissionTypes(PermissionType.CREATE_DECISION_INSTANCE)
            .send()
            .join()
            .getAuthorizationKey();
    final var deploymentKey =
        camundaClient
            .newDeployResourceCommand()
            .addResourceFromClasspath("dmn/decision-table.dmn")
            .send()
            .join()
            .getKey();
    new ZeebeResourcesHelper(camundaClient).waitUntilDeploymentIsDone(deploymentKey);

    Awaitility.await("until identity state is distributed")
        .atMost(Duration.ofMinutes(2))
        .untilAsserted(
            () -> {
              assertThat(
                      RecordingExporter.userRecords(UserIntent.CREATED)
                          .withUsername(decisionUsername)
                          .limit(PARTITIONS_COUNT)
                          .count())
                  .isEqualTo(PARTITIONS_COUNT);
              assertThat(
                      RecordingExporter.authorizationRecords(AuthorizationIntent.CREATED)
                          .withAuthorizationKey(authorizationKey)
                          .limit(PARTITIONS_COUNT)
                          .count())
                  .isEqualTo(PARTITIONS_COUNT);
            });
  }

  private Camunda getRestoreConfig(final Camunda brokerCfg, final Path workingDirectory) {
    final var unifiedRestoreConfig = new Camunda();
    unifiedRestoreConfig.getCluster().setNodeId(brokerCfg.getCluster().getNodeId());
    unifiedRestoreConfig.getCluster().setPartitionCount(brokerCfg.getCluster().getPartitionCount());

    final var dataDirectory =
        ConfigurationUtil.toAbsolutePath(
            brokerCfg.getData().getPrimaryStorage().getDirectory(), workingDirectory.toString());
    unifiedRestoreConfig.getData().getPrimaryStorage().setDirectory(dataDirectory);
    unifiedRestoreConfig
        .getCluster()
        .setReplicationFactor(brokerCfg.getCluster().getReplicationFactor());
    unifiedRestoreConfig.getCluster().setSize(brokerCfg.getCluster().getSize());

    final var backupConfig = unifiedRestoreConfig.getData().getPrimaryStorage().getBackup();
    backupConfig.setStore(PrimaryStorageBackup.BackupStoreType.FILESYSTEM);
    final var filesystem = new Filesystem();
    filesystem.setBasePath(
        brokerCfg.getData().getPrimaryStorage().getBackup().getFilesystem().getBasePath());
    backupConfig.setFilesystem(filesystem);
    return unifiedRestoreConfig;
  }

  @Test
  void shouldDeployProcessesToNewPartitionsAndStartNewInstances() {
    // given
    final var desiredPartitionCount = PARTITIONS_COUNT + 1;
    cluster.awaitHealthyTopology();

    // when
    executeScaling(desiredPartitionCount);

    // then
    createInstanceWithAJobOnAllPartitions(camundaClient, JOB_TYPE, desiredPartitionCount);
  }

  @Test
  void shouldScaleWhenGlobalStateIsLarge() {
    // given
    final int totalCount = 1000;
    final var desiredPartitionCount = PARTITIONS_COUNT + 1;
    cluster.awaitHealthyTopology();

    // A 400KB string that will be part of process definitions
    final var bigString = "B".repeat(400 * 1024);
    final var numProcessDefinitions = 100;
    final var processIds =
        IntStream.range(0, numProcessDefinitions).mapToObj(i -> "processId-" + i).toList();

    final var processDefinitionId =
        processIds.stream()
            .map(
                id ->
                    Bpmn.createExecutableProcess(id)
                        .startEvent()
                        .serviceTask(
                            "task",
                            t -> t.zeebeJobType("jobType").zeebeProperty("longProperty", bigString))
                        .endEvent()
                        .done())
            .toList();

    processDefinitionId.forEach(process -> deployProcessModel(camundaClient, process, false));

    final int batches = totalCount / 100;
    for (int b = 0; b < batches; b++) {
      final var batchId = b;
      final var futures =
          IntStream.range(0, 100)
              .mapToObj(i -> createGroupWithIdx(i * 100 + batchId))
              .toList()
              .toArray(CompletableFuture[]::new);
      CompletableFuture.allOf(futures).join();
    }

    awaitAllGroupsDistributed(totalCount);

    // when
    executeScaling(desiredPartitionCount);

    // then
    var iteration = 0;
    for (final var id : processIds) {
      iteration++;
      if (iteration % 10 == 0) {
        createInstanceWithAJobOnAllPartitions(
            camundaClient, JOB_TYPE, desiredPartitionCount, false, id);
      }
    }
  }

  private CompletableFuture<CreateGroupResponse> createGroupWithIdx(final int userIdx) {
    return camundaClient
        .newCreateGroupCommand()
        .groupId("Group" + userIdx)
        .name("Group#" + userIdx)
        .send()
        .toCompletableFuture();
  }

  private void awaitAllGroupsDistributed(final int count) {
    RecordingExporter.await(Duration.ofMinutes(2))
        .until(
            () ->
                RecordingExporter.commandDistributionRecords()
                        .withDistributionIntent(GroupIntent.CREATE)
                        .withIntent(CommandDistributionIntent.FINISHED)
                        .limit(count)
                        .count()
                    == count);
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 3})
  public void shouldStartProcessInstancesDeployedBeforeScaleUp(final int partitionsToAdd) {
    // given
    final var desiredPartitionCount = PARTITIONS_COUNT + partitionsToAdd;
    cluster.awaitHealthyTopology();

    // when
    deployProcessModel(camundaClient, JOB_TYPE, PROCESS_ID);

    executeScaling(desiredPartitionCount);

    for (int i = 0; i < 20; i++) {
      createInstanceWithAJobOnAllPartitions(
          camundaClient, JOB_TYPE, desiredPartitionCount, false, PROCESS_ID);
    }

    cluster.awaitHealthyTopology();
  }

  @Test
  public void shouldStartProcessInstancesDeployedWhenScalingUp() {
    // given
    final var desiredPartitionCount = PARTITIONS_COUNT + 3;
    cluster.awaitHealthyTopology();

    deployProcessModel(camundaClient, JOB_TYPE, "baseProcess");
    // when
    scaleToPartitions(desiredPartitionCount);

    final var processIds = new ArrayList<String>();
    for (int i = 0; i < 10; i++) {
      final var id = "processId-" + i;
      processIds.add(id);
      // do not wait for the deployment to be distributed to all partitions
      final var deploymentKey = deployProcessModel(camundaClient, JOB_TYPE, id, false);
      LOG.debug("Deployed process model with id: {}, key: {}", id, deploymentKey);
    }

    awaitScaleUpCompletion(desiredPartitionCount);

    // then
    for (final var processId : processIds) {
      createInstanceWithAJobOnAllPartitions(
          camundaClient, JOB_TYPE, desiredPartitionCount, false, processId);
    }

    cluster.awaitHealthyTopology();
  }

  @Test
  public void shouldScaleUpMultipleTimes() {
    // given
    final var firstScaleUp = PARTITIONS_COUNT + 1;
    final var secondScaleUp = firstScaleUp + 1;

    cluster.awaitHealthyTopology();

    // Scale up to first partition count
    executeScaling(firstScaleUp);

    createInstanceWithAJobOnAllPartitions(camundaClient, JOB_TYPE, firstScaleUp, true, PROCESS_ID);

    // when
    // Scale up to second partition count
    executeScaling(secondScaleUp);

    // then
    createInstanceWithAJobOnAllPartitions(
        camundaClient, JOB_TYPE, secondScaleUp, false, PROCESS_ID);
    cluster.awaitHealthyTopology();
  }

  @Test
  public void shouldDeleteBootstrapSnapshotWhenScalingIsDone() {
    cluster.awaitHealthyTopology();
    deployProcessModel(camundaClient, JOB_TYPE, PROCESS_ID);
    final var targetPartitionCount = PARTITIONS_COUNT + 1;

    final var partition1Leader = cluster.leaderForPartition(1);

    final var directory =
        Path.of(
            ConfigurationUtil.toAbsolutePath(
                partition1Leader.unifiedConfig().getData().getPrimaryStorage().getDirectory(),
                partition1Leader.getWorkingDirectory().toString()));
    final var bootstrapSnapshotDirectory =
        directory.resolve("default/partitions/1/bootstrap-snapshots/1-1-0-0-0");
    scaleToPartitions(targetPartitionCount);
    Awaitility.await("until snapshot is created")
        // to limit flakyness, the folder is checked every millisecond
        .pollInterval(Duration.ofMillis(1))
        .untilAsserted(
            () -> {
              assertThat(bootstrapSnapshotDirectory).exists();
            });
    awaitScaleUpCompletion(targetPartitionCount);

    Awaitility.await("until snapshot is created")
        // to limit flakyness, the folder is checked every millisecond
        .pollInterval(Duration.ofMillis(1))
        .untilAsserted(
            () -> {
              assertThat(bootstrapSnapshotDirectory).doesNotExist();
            });
  }

  @ParameterizedTest
  @EnumSource(RestartTarget.class)
  public void shouldSucceedScaleUpWhenCriticalNodesRestart(final RestartTarget restartTarget) {
    // given - healthy cluster
    cluster.awaitCompleteTopology();
    deployProcessModel(camundaClient, JOB_TYPE, PROCESS_ID);
    final var targetPartitionCount = PARTITIONS_COUNT + 1;

    final var member0 = MemberId.from("0");
    if (RestartTarget.BOOTSTRAP_NODE == restartTarget
        && cluster.leaderForPartition(1).nodeId().equals(member0)) {
      // if we need to restart the bootstrap node, make sure that it's not the same as the
      // leader for partition 1`
      LOG.info(
          "Restarting node {} because it's the leader for partition 1 and the target node for bootstrapping ",
          member0);
      cluster.leaderForPartition(1).stop().start();
      cluster.awaitCompleteTopology();
    }
    // when - start scaling up
    scaleToPartitions(targetPartitionCount);

    // Restart the appropriate node based on the test argument
    final var brokerToRestart = restartTarget.restart(cluster);

    LOG.info("Restarting node {} ", brokerToRestart.nodeId());
    brokerToRestart.stop().start();
    LOG.info("Restarted node {} ", brokerToRestart.nodeId());
    Awaitility.await("restarted broker is ready")
        .until(
            () -> {
              try {
                brokerToRestart.healthActuator().ready();
                return true;
              } catch (final Exception e) {
                return false;
              }
            });

    // then - scale up should still complete successfully
    awaitScaleUpCompletion(targetPartitionCount);

    // Verify the new partition is functional
    createInstanceWithAJobOnAllPartitions(
        camundaClient, JOB_TYPE, targetPartitionCount, false, PROCESS_ID);
    cluster.awaitHealthyTopology();
  }

  @Test
  public void shouldBePossibleToRestoreFromBackupBeforeScaling() throws IOException {
    // given
    final var desiredPartitionCount = PARTITIONS_COUNT + 1;
    cluster.awaitHealthyTopology();
    final var backupId = 1L;

    // when
    backupActuator.take(backupId);
    assertBackupIsCompleted(backupId);

    executeScaling(desiredPartitionCount);

    // then
    restartClusterFromBackup(backupId, PARTITIONS_COUNT);

    assertThatRoutingStateMatches(
        new RoutingState()
            .requestHandling(new RequestHandlingAllPartitions(3).strategy("AllPartitions"))
            .messageCorrelation(new MessageCorrelationHashMod("HashMod", 3)));
  }

  @Test
  public void shouldBePossibleToRestoreFromBackupTakenAfterScaleup() throws IOException {
    // given
    final var desiredPartitionCount = PARTITIONS_COUNT + 1;
    cluster.awaitHealthyTopology();
    final AtomicLong backupId = new AtomicLong();

    // when
    scaleToPartitions(desiredPartitionCount);
    awaitScaleUpCompletion(desiredPartitionCount);

    final var routingStateAfterScaling = clusterActuator.getTopology().getRouting();

    assertThatNoException().isThrownBy(() -> backupActuator.take(backupId.incrementAndGet()));

    final var successfulBackupId = backupId.get();
    assertBackupIsCompleted(successfulBackupId);

    restartClusterFromBackup(successfulBackupId, desiredPartitionCount);

    assertThatRoutingStateMatches(routingStateAfterScaling);
  }

  @Test
  public void shouldNotBreakMessageCorrelation() {
    // given
    cluster.awaitHealthyTopology();
    final var correlationKeyVariable = "correlationKey";
    final var processId = "PROCESS_WITH_MESSAGE";
    final var process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .intermediateCatchEvent(
                "catch-me",
                b ->
                    b.message(
                        m ->
                            m.name("message")
                                .zeebeCorrelationKeyExpression(correlationKeyVariable)))
            .endEvent()
            .done();

    final var deploymentKey =
        camundaClient
            .newDeployResourceCommand()
            .addProcessModel(process, "process.bpmn")
            .send()
            .join()
            .getKey();
    new ZeebeResourcesHelper(camundaClient).waitUntilDeploymentIsDone(deploymentKey);
    final var targetPartitionCount = PARTITIONS_COUNT + 1;

    final var variableProvider = new CorrelationKeyVariableProvider();

    createInstanceOnAllPartitions(
        camundaClient,
        PARTITIONS_COUNT,
        processId,
        variableProvider.supplier(correlationKeyVariable));

    // when
    executeScaling(targetPartitionCount);

    createInstanceOnAllPartitions(
        camundaClient,
        targetPartitionCount,
        processId,
        variableProvider.supplier(correlationKeyVariable));

    // then
    // After creating instances, wait for subscriptions to be established
    variableProvider.correlateAllMessages(camundaClient, "message");
  }

  @ParameterizedTest
  @EnumSource(value = TestCase.class)
  public void shouldNotBreakProcessWithStartEvents(final TestCase testCase) {
    // given
    cluster.awaitHealthyTopology();
    final var correlationKeyVariable = "correlationKey";
    final var processId = "PROCESS_WITH_MESSAGE_START";
    final var continueMessageName = "continueMessage";
    // Create process with message start event and intermediate message event
    final var process =
        testCase
            .setupStartEvent(Bpmn.createExecutableProcess(processId))
            .intermediateCatchEvent(
                "intermediate-message",
                b ->
                    b.message(
                        m ->
                            m.name(continueMessageName)
                                .zeebeCorrelationKeyExpression(correlationKeyVariable)))
            .endEvent()
            .done();

    final var deploymentKey =
        camundaClient
            .newDeployResourceCommand()
            .addProcessModel(process, "process-with-message-start.bpmn")
            .send()
            .join()
            .getKey();
    new ZeebeResourcesHelper(camundaClient).waitUntilDeploymentIsDone(deploymentKey);

    final var targetPartitionCount = PARTITIONS_COUNT + 1;
    final var variableProvider = new CorrelationKeyVariableProvider();

    // Start some instances before scaling by publishing messages
    testCase.startProcessInstances(
        camundaClient, PARTITIONS_COUNT * 5, variableProvider.supplier(correlationKeyVariable));

    // Correlation keys grow with every publish, so the ones above this mark belong to instances
    // started after scaling
    final var lastKeyBeforeScaling = variableProvider.messageId.get();

    // when
    executeScaling(targetPartitionCount);

    // Start instances after scaling until every expected partition received a command. For
    // signals this is the partition that took the broadcast, so the exporter check below is what
    // proves an instance started there.
    // Message correlation keeps hashing onto the original partitions while scaling up, so message
    // start events never create instances on the new partition. A signal is broadcast to all
    // partitions.
    final var lastExpectedPartition =
        testCase == TestCase.MESSAGE ? PARTITIONS_COUNT : targetPartitionCount;
    final var expectedPartitions = IntStream.rangeClosed(1, lastExpectedPartition).boxed().toList();
    final var partitionsReached = new HashSet<Integer>();
    for (int i = 0; i < 200 && !partitionsReached.containsAll(expectedPartitions); i++) {
      partitionsReached.addAll(
          testCase.startProcessInstances(
              camundaClient, 1, variableProvider.supplier(correlationKeyVariable)));
    }

    // then - verify that message start events work and intermediate messages can be correlated
    assertThat(partitionsReached).containsExactlyInAnyOrderElementsOf(expectedPartitions);
    for (final var partitionId : expectedPartitions) {
      assertThat(
              RecordingExporter.variableRecords(VariableIntent.CREATED)
                  .withPartitionId(partitionId)
                  .withName(correlationKeyVariable)
                  .filter(record -> record.getValue().getBpmnProcessId().equals(processId))
                  .filter(
                      record ->
                          Integer.parseInt(record.getValue().getValue()) > lastKeyBeforeScaling)
                  .findAny())
          .describedAs("a process instance is started on partition %d after scaling", partitionId)
          .isPresent();
    }
    variableProvider.correlateAllMessages(camundaClient, continueMessageName);
  }

  private void executeScaling(final int desiredPartitionCount) {
    final var beforeScaling = Instant.now();
    scaleToPartitions(desiredPartitionCount);
    awaitScaleUpCompletion(desiredPartitionCount);
    final var afterScaling = Instant.now();
    final var scalingTimeMs = afterScaling.toEpochMilli() - beforeScaling.toEpochMilli();
    LOG.info("Scaling took {}", Duration.ofMillis(scalingTimeMs));

    assertThat(scalingTimeMs).isLessThan(40_000);
  }

  public void assertThatRoutingStateMatches(final RoutingState routingState) {
    Awaitility.await("until topology is restored correctly")
        .atMost(Duration.ofSeconds(30))
        .untilAsserted(
            () -> {
              final var topology = clusterActuator.getTopology();
              assertThat(topology.getRouting()).isNotNull();
              assertThat(topology.getRouting().getRequestHandling())
                  .isEqualTo(routingState.getRequestHandling());
              assertThat(topology.getRouting().getMessageCorrelation())
                  .isEqualTo(routingState.getMessageCorrelation());
            });
  }

  private void assertBackupIsCompleted(final long backupId) {
    Awaitility.await("until backup is ready")
        .timeout(Duration.ofMinutes(1))
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () -> {
              try {
                final var backupInfo = backupActuator.status(backupId);
                assertThat(backupInfo.getState()).isEqualTo(StateCode.COMPLETED);
              } catch (final Exception e) {
                LOG.error("Failed to get backup status for backupId: {}", backupId, e);
                fail(e);
              }
            });
  }

  private void restartClusterFromBackup(final long backupId, final int desiredPartitionCount)
      throws IOException {
    cluster.close();
    LOG.info("Cluster stopped, restoring all brokers");

    restoreAllBrokers(backupId, desiredPartitionCount);

    LOG.info("All brokers restored, starting cluster");
    // then
    // the topology is restored to the desired partition count and message correlation
    cluster.start();
    cluster.awaitCompleteTopology(
        cluster.brokers().size(),
        desiredPartitionCount,
        cluster.replicationFactor(),
        Duration.ofMinutes(2));
  }

  private void restoreAllBrokers(final long backupId, final int desiredPartitionCount)
      throws IOException {
    for (final var broker : cluster.brokers().values()) {
      LOG.debug("Restoring broker: {}", broker.nodeId());
      final var workingDirectory = broker.getWorkingDirectory();
      final var dataFolder =
          Path.of(
              ConfigurationUtil.toAbsolutePath(
                  broker.unifiedConfig().getData().getPrimaryStorage().getDirectory(),
                  workingDirectory.toString()));
      FileUtil.deleteFolderIfExists(dataFolder);

      Files.createDirectories(dataFolder);
      broker.unifiedConfig().getCluster().setPartitionCount(desiredPartitionCount);
      try (final var restoreApp =
          new TestRestoreApp(getRestoreConfig(broker.unifiedConfig(), workingDirectory))
              .withBackupId(backupId)) {
        awaitRestored(restoreApp, broker.nodeId());
      }
      FileUtil.flushDirectory(dataFolder);
    }
  }

  /**
   * Restoring is unbounded, so a partition that never finishes leaves the caller blocked forever.
   * The class-level {@link Timeout} does not help: it only compares elapsed time once the test
   * method returns, so a blocked restore takes down the whole CI job without a single test result.
   * Run the restore on its own thread instead, and report where it got stuck if it overruns.
   */
  private void awaitRestored(final TestRestoreApp restoreApp, final MemberId nodeId) {
    final var restoreExecutor =
        Executors.newSingleThreadExecutor(
            command -> Thread.ofPlatform().daemon().name("restore-" + nodeId).unstarted(command));
    try {
      CompletableFuture.runAsync(restoreApp::start, restoreExecutor)
          .get(RESTORE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (final TimeoutException e) {
      fail(
          "Expected broker %s to be restored within %s, but it is still restoring. Thread dump:%n%s"
              .formatted(nodeId, RESTORE_TIMEOUT, threadDump()));
    } catch (final ExecutionException e) {
      fail("Failed to restore broker %s".formatted(nodeId), e.getCause());
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      fail("Interrupted while restoring broker %s".formatted(nodeId), e);
    } finally {
      restoreExecutor.shutdownNow();
    }
  }

  /**
   * Partitions are restored on virtual threads, which {@link Thread#getAllStackTraces()} does not
   * report, so take a JVM thread dump that covers them.
   */
  private static String threadDump() {
    try {
      final var dumpFile = Files.createTempFile("restore-thread-dump", ".txt");
      // dumpThreads refuses to write to a file that already exists
      Files.delete(dumpFile);
      ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
          .dumpThreads(dumpFile.toAbsolutePath().toString(), ThreadDumpFormat.TEXT_PLAIN);
      return Files.readString(dumpFile);
    } catch (final IOException e) {
      return "Failed to capture a thread dump: " + e;
    }
  }

  private PlannedOperationsResponse scaleToPartitions(final int desiredPartitionCount) {
    return clusterActuator.patchCluster(
        new ClusterConfigPatchRequest()
            .partitions(
                new ClusterConfigPatchRequestPartitions()
                    .count(desiredPartitionCount)
                    .replicationFactor(3)),
        false,
        false);
  }

  private void awaitScaleUpCompletion(final int desiredPartitionCount) {
    Awaitility.await("until scaling is done")
        .atMost(Duration.ofMinutes(2))
        .catchUncaughtExceptions()
        .logging()
        .pollInterval(Duration.ofMillis(500))
        .untilAsserted(
            () -> {
              final var topology = clusterActuator.getTopology();
              assertThat(topology.getRouting()).isNotNull();
              final var requestHandling = topology.getRouting().getRequestHandling();
              assertThat(requestHandling).isInstanceOf(RequestHandlingAllPartitions.class);
              final var allPartitions = (RequestHandlingAllPartitions) requestHandling;
              assertThat(allPartitions.getPartitionCount()).isEqualTo(desiredPartitionCount);
            });
    verifyExistingDecisionCanBeEvaluatedOnPartition(desiredPartitionCount);
  }

  private void verifyExistingDecisionCanBeEvaluatedOnPartition(final int partitionId) {
    try (final var decisionClient =
        AuthorizationsUtil.createClient(
            cluster.availableGateway(), decisionUsername, decisionPassword)) {

      Awaitility.await("until the new partition evaluates the existing decision")
          .atMost(Duration.ofMinutes(2))
          .ignoreExceptions()
          .untilAsserted(
              () -> {
                final var response =
                    decisionClient
                        .newEvaluateDecisionCommand()
                        .decisionId("jedi_or_sith")
                        .variable("lightsaberColor", "blue")
                        .send()
                        .toCompletableFuture()
                        .join();
                assertThat(response.getDecisionOutput()).isEqualTo("\"Jedi\"");
                assertThat(Protocol.decodePartitionId(response.getDecisionEvaluationKey()))
                    .isEqualTo(partitionId);
                assertThat(
                        RecordingExporter.decisionEvaluationRecords(
                                DecisionEvaluationIntent.EVALUATED)
                            .withPartitionId(partitionId)
                            .withDecisionId("jedi_or_sith")
                            .findAny())
                    .isPresent();
              });
    }
  }

  static class CorrelationKeyVariableProvider {

    final AtomicInteger messageId = new AtomicInteger();
    final ArrayBlockingQueue<Integer> correlationKeys = new ArrayBlockingQueue<>(1024);

    Supplier<Map<String, Object>> supplier(final String name) {
      return () -> {
        final var key = messageId.incrementAndGet();
        if (!correlationKeys.add(key)) {
          throw new IllegalStateException("Too many correlation keys created");
        }
        return Map.of(name, key);
      };
    }

    void correlateAllMessages(final CamundaClient camundaClient, final String messageName) {
      while (!correlationKeys.isEmpty()) {
        final var key = correlationKeys.poll();
        Awaitility.await("until process instance with variable" + key + " is started")
            .timeout(Duration.ofSeconds(5))
            .pollInterval(Duration.ofMillis(100))
            .untilAsserted(
                () -> {
                  // Broadcast continue signal to verify subscriptions are ready
                  assertThat(
                          camundaClient
                              .newCorrelateMessageCommand()
                              .messageName(messageName)
                              .correlationKey(String.valueOf(key))
                              .send()
                              .toCompletableFuture())
                      .succeedsWithin(Duration.ofSeconds(5))
                      .satisfies(r -> assertThat(r.getMessageKey()).isNotNull().isPositive());
                });
      }
    }
  }

  enum RestartTarget {
    PARTITION_1_LEADER,
    BOOTSTRAP_NODE;

    public TestStandaloneBroker restart(final TestCluster cluster) {
      return switch (this) {
        case PARTITION_1_LEADER -> cluster.leaderForPartition(1);
        case BOOTSTRAP_NODE -> cluster.brokers().get(MEMBER_0);
      };
    }
  }

  enum TestCase {
    MESSAGE,
    SIGNAL;

    String start() {
      return "start";
    }

    String messageName() {
      return "start";
    }

    String correlationKeyVariable() {
      return "correlationKey";
    }

    AbstractStartEventBuilder<?> setupStartEvent(final ProcessBuilder builder) {
      return switch (this) {
        case MESSAGE ->
            builder
                .startEvent(start())
                .message(
                    m ->
                        m.name(messageName())
                            .zeebeCorrelationKeyExpression(correlationKeyVariable()));
        case SIGNAL -> builder.startEvent(start()).signal(messageName());
      };
    }

    /** Returns the partitions that handled the commands, decoded from the response keys. */
    Set<Integer> startProcessInstances(
        final CamundaClient camundaClient,
        final int count,
        final Supplier<Map<String, Object>> correlationKeyProvider) {
      final var partitions = new HashSet<Integer>();
      switch (this) {
        case MESSAGE -> {
          for (int i = 0; i < count; i++) {
            final var variables = correlationKeyProvider.get();
            final var response =
                camundaClient
                    .newPublishMessageCommand()
                    .messageName(messageName())
                    .correlationKey(String.valueOf(variables.get(correlationKeyVariable())))
                    .variables(variables)
                    .send()
                    .join();
            partitions.add(Protocol.decodePartitionId(response.getMessageKey()));
          }
        }
        case SIGNAL -> {
          for (int i = 0; i < count; i++) {
            final var response =
                camundaClient
                    .newBroadcastSignalCommand()
                    .signalName(messageName())
                    .variables(correlationKeyProvider.get())
                    .send()
                    .join();
            partitions.add(Protocol.decodePartitionId(response.getKey()));
          }
        }
        default -> throw new IllegalArgumentException("Invalid enum case " + this);
      }
      return partitions;
    }
  }
}
