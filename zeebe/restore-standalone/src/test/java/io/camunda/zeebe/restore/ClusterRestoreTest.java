/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.restore;

import static io.camunda.zeebe.restore.ClusterRestore.TargetDataPolicy.REPLACE_SELECTED;
import static io.camunda.zeebe.restore.ClusterRestore.TargetDataPolicy.REQUIRE_EMPTY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.system.configuration.BrokerCfg;
import io.camunda.zeebe.broker.system.configuration.PartitioningCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.Scheme;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneAwareCfg;
import io.camunda.zeebe.broker.system.configuration.partitioning.ZoneCfg;
import io.camunda.zeebe.dynamic.config.PersistedCurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.impl.serializer.ProtoBufSerializer;
import io.camunda.zeebe.dynamic.config.state.CurrentClusterConfiguration;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupConfiguration;
import io.camunda.zeebe.dynamic.config.state.PartitionGroupOperation.UpdateRoutingState;
import io.camunda.zeebe.dynamic.config.state.PartitionRestore;
import io.camunda.zeebe.dynamic.config.state.RoutingState;
import io.camunda.zeebe.dynamic.config.state.RoutingState.MessageCorrelation.HashMod;
import io.camunda.zeebe.dynamic.config.state.RoutingState.RequestHandling.AllPartitions;
import io.camunda.zeebe.restore.ClusterRestore.PhysicalTenantRestoreTarget;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.concurrent.ExecutionException;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ClusterRestoreTest {

  private static final String OTHER_TENANT = "tenanta";
  private static final MemberId LOCAL_MEMBER = MemberId.from("0");

  /**
   * The data directory is the node's, not any one physical tenant's, so {@link ClusterRestore}
   * verifies it rather than each {@link RestoreManager} — after the first tenant restores into it,
   * it is no longer empty.
   */
  @Test
  void shouldRejectRestoringNoPhysicalTenantAtAll(@TempDir final Path dir) {
    assertThatThrownBy(() -> clusterRestore(dir, Map.of()))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("at least one physical tenant");
  }

  private static Map<String, Map<Integer, PartitionRestore>> selection(
      final String... physicalTenantIds) {
    final Map<String, Map<Integer, PartitionRestore>> selection = new LinkedHashMap<>();
    for (final var physicalTenantId : physicalTenantIds) {
      selection.put(physicalTenantId, Map.of(1, PartitionRestore.ofBackups(1L)));
    }
    return selection;
  }

  private static byte[] fileContent(final Path dir) throws IOException {
    return Files.readAllBytes(dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME));
  }

  private static CurrentClusterConfiguration read(final Path dir) {
    return PersistedCurrentClusterConfiguration.ofFile(
            dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
            new ProtoBufSerializer())
        .getConfiguration();
  }

  /**
   * A single-broker cluster restoring the given physical tenants, each with its own partition count
   * so the written groups can be told apart by the partitions they carry.
   */
  private static ClusterRestore clusterRestore(
      final Path dir, final Map<String, Integer> partitionCountPerTenant) {
    final var root = brokerCfg(dir, partitionCountPerTenant.getOrDefault("default", 1));
    final Map<String, PhysicalTenantRestoreTarget> targets = new LinkedHashMap<>();
    partitionCountPerTenant.forEach(
        (physicalTenantId, partitionCount) ->
            targets.put(
                physicalTenantId,
                new PhysicalTenantRestoreTarget(
                    PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID.equals(physicalTenantId)
                        ? root
                        : brokerCfg(dir, partitionCount),
                    TestRestorableBackupStore::new)));
    return new ClusterRestore(root, targets, new SimpleMeterRegistry());
  }

  private static BrokerCfg brokerCfg(final Path dir, final int partitionCount) {
    final var configuration = new BrokerCfg();
    configuration.getData().setDirectory(dir.toString());
    final var cluster = configuration.getCluster();
    cluster.setNodeId(0);
    cluster.setClusterSize(1);
    cluster.setReplicationFactor(1);
    cluster.setPartitionsCount(partitionCount);
    return configuration;
  }

  @Nested
  class DataDirectory {

    @Test
    void shouldPruneOnlyTheDefaultTenantWhileOtherTenantsKeepTheirData(@TempDir final Path dir)
        throws IOException {
      // given — a node holding data of two tenants
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 1));
      final var staleDefault = Files.createDirectories(dir.resolve("default/partitions/1"));
      Files.createFile(staleDefault.resolve("stale"));
      final var otherData = Files.createDirectories(dir.resolve(OTHER_TENANT + "/partitions/1"));
      Files.createFile(otherData.resolve("keep"));

      // when — only the default tenant is restored. It has no real backups, so the restore fails
      // after preparing the target.
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(selection("default"), REPLACE_SELECTED, false, List.of()))
          .isNotInstanceOf(DirectoryNotEmptyException.class);

      // then — the default tenant was pruned rather than rejected, the other tenant untouched
      assertThat(staleDefault.resolve("stale")).doesNotExist();
      assertThat(otherData.resolve("keep")).exists();
    }

    @Test
    void shouldFailWhenDirectoryIsNotEmpty(@TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));

      // when
      Files.createDirectory(dir.resolve("other-data"));

      // then
      assertThatThrownBy(
              () -> clusterRestore.restore(selection("default"), REQUIRE_EMPTY, false, List.of()))
          .isInstanceOf(DirectoryNotEmptyException.class);
    }

    @Test
    void shouldIgnoreConfigurableFilesInTarget(@TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));

      // when - create ignored files
      Files.createDirectory(dir.resolve("lost+found"));
      Files.createFile(dir.resolve(".DS_Store"));
      Files.createFile(dir.resolve("Thumbs.db"));

      // then - the directory check passes and the restore proceeds far enough to look for backups,
      // which is where it fails: the fake backup store holds none
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection("default"),
                      REQUIRE_EMPTY,
                      false,
                      List.of("lost+found", ".DS_Store", "Thumbs.db")))
          .isInstanceOf(ExecutionException.class)
          .cause()
          .isInstanceOf(NoSuchElementException.class);
    }

    @Test
    void shouldFailWhenNonIgnoredFileExists(@TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));

      // when
      Files.createDirectory(dir.resolve("lost+found"));
      Files.createFile(dir.resolve("important-data.txt"));

      // then
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection("default"), REQUIRE_EMPTY, false, List.of("lost+found")))
          .isInstanceOf(DirectoryNotEmptyException.class);
    }

    @Test
    void shouldDeleteTheRestoredDataWhenTheTopologyCannotBeWritten(@TempDir final Path dir)
        throws IOException {
      // given - a topology write that fails. Both names are ignored in the target, so the check
      // that the directory is empty passes.
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));
      clusterRestore.restoreTopologyFile();
      final var topologyFileName = PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME;
      final var temporaryTopologyFileName = topologyFileName + ".tmp";
      final var topologyFile = dir.resolve(topologyFileName);
      // the topology file is written to a temporary file and then moved into place, so this
      // directory is what fails that write: writing into a directory fails for any user
      Files.createDirectory(dir.resolve(temporaryTopologyFileName));

      // when - there are no partitions to restore, so the only thing that can fail is the topology
      // file, written after the data of the tenants is in place
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      Map.of("default", Map.<Integer, PartitionRestore>of()),
                      REQUIRE_EMPTY,
                      false,
                      List.of(topologyFileName, temporaryTopologyFileName)))
          .isInstanceOf(IOException.class);

      // then - the data of the run is deleted, as it is for any other failure of the restore
      assertThat(topologyFile).doesNotExist();
    }
  }

  /**
   * The topology file the restored brokers boot from.
   *
   * <p>Three properties matter to them, and none is observable from the restored partition data:
   * every restored physical tenant has a partition group, each group's restore operation is
   * actually pending, and the whole configuration is recognizable as post-restore. Miss the second
   * and no group ever gets a routing state; miss the third and every non-coordinator races the
   * coordinator's post-restore version bump and shuts itself down.
   */
  @Nested
  class TopologyFile {

    @Test
    void shouldWriteAGroupForEveryRestoredPhysicalTenant(@TempDir final Path dir)
        throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 3, OTHER_TENANT, 2));

      // when
      clusterRestore.restoreTopologyFile();

      // then
      final var written = read(dir);
      assertThat(written.partitionGroups())
          .containsOnlyKeys(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, OTHER_TENANT);
      assertThat(
              written
                  .partitionGroup(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID)
                  .members()
                  .get(LOCAL_MEMBER)
                  .partitions())
          .containsOnlyKeys(1, 2, 3);
      assertThat(written.partitionGroup(OTHER_TENANT).members().get(LOCAL_MEMBER).partitions())
          .containsOnlyKeys(1, 2);
    }

    @Test
    void shouldActivateTheRestoreOperationOfEveryGroup(@TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 1));

      // when
      clusterRestore.restoreTopologyFile();

      // then — activated, not merely pending on the plan: nothing activates it later, because only
      // a legacy-format file is migrated (and activated) on read
      read(dir)
          .partitionGroups()
          .forEach(
              (groupId, group) -> {
                assertThat(group.pendingChanges())
                    .describedAs("group %s has an activated change", groupId)
                    .isPresent();
                assertThat(group.pendingChanges().orElseThrow().operations().values())
                    .describedAs("group %s runs exactly one UpdateRoutingState", groupId)
                    .singleElement()
                    .extracting(planned -> planned.operation())
                    .isInstanceOf(UpdateRoutingState.class);
                assertThat(group.version())
                    .describedAs("group %s version moved at the plan boundary", groupId)
                    .isGreaterThan(PartitionGroupConfiguration.INITIAL_VERSION);
              });
    }

    @Test
    void shouldWriteAConfigurationRecognizableAsPostRestore(@TempDir final Path dir)
        throws IOException {
      // given — more than one physical tenant, which is what a single-group-only check would miss
      final var clusterRestore = clusterRestore(dir, Map.of("default", 2, OTHER_TENANT, 2));

      // when
      clusterRestore.restoreTopologyFile();

      // then
      assertThat(read(dir).isAfterRestore()).isTrue();
    }

    @Test
    void shouldWriteASingleTenantConfigurationRecognizableAsPostRestore(@TempDir final Path dir)
        throws IOException {
      // given — the unchanged single-tenant case must keep behaving the same
      final var clusterRestore = clusterRestore(dir, Map.of("default", 2));

      // when
      clusterRestore.restoreTopologyFile();

      // then
      final var written = read(dir);
      assertThat(written.partitionGroups())
          .containsOnlyKeys(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID);
      assertThat(written.isAfterRestore()).isTrue();
    }

    @Test
    void shouldTargetZoneQualifiedCoordinatorInZoneAwareCluster(@TempDir final Path dir)
        throws IOException {
      // given — 2 zones: us-east (2 brokers), us-west (1 broker)
      final var zoneAwareCfg =
          new ZoneAwareCfg(
              List.of(new ZoneCfg("us-east", 2, 1, 1000), new ZoneCfg("us-west", 1, 1, 500)));
      final var partitioningCfg = new PartitioningCfg();
      partitioningCfg.setScheme(Scheme.ZONE_AWARE);
      partitioningCfg.setZoneAware(zoneAwareCfg);

      final var brokerCfg = brokerCfg(dir, 2);
      brokerCfg.getCluster().setClusterSize(3);
      brokerCfg.getCluster().setReplicationFactor(2);
      brokerCfg.getCluster().setZone("us-east");
      brokerCfg.getCluster().setNodeId(0);
      brokerCfg.getExperimental().setPartitioning(partitioningCfg);

      final var targets =
          Map.of(
              PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
              new PhysicalTenantRestoreTarget(brokerCfg, TestRestorableBackupStore::new));
      final var clusterRestore = new ClusterRestore(brokerCfg, targets, new SimpleMeterRegistry());

      // when
      clusterRestore.restoreTopologyFile();

      // then — coordinator in us-east with node 0 is "us-east_0", not bare "0"
      final var written = read(dir);
      final var expectedCoordinator = MemberId.from("us-east", 0);
      written
          .partitionGroups()
          .forEach(
              (groupId, group) -> {
                final var plannedOperation =
                    group
                        .pendingChanges()
                        .orElseThrow()
                        .operations()
                        .values()
                        .iterator()
                        .next()
                        .operation();
                assertThat(plannedOperation).isInstanceOf(UpdateRoutingState.class);
                final var updateRouting = (UpdateRoutingState) plannedOperation;
                assertThat(updateRouting.memberId()).isEqualTo(expectedCoordinator);
              });
    }

    @Test
    void shouldOnlyRecreateTopologyFileOnSelectedCoordinatorInZoneAwareCluster(
        @TempDir final Path eastDir, @TempDir final Path westDir)
        throws IOException, ExecutionException, InterruptedException {
      // given — 2 zones: us-east (2 brokers), us-west (1 broker).
      // Both us-east_0 and us-west_0 have nodeId 0, but only us-east_0 is the coordinator.
      final var zoneAwareCfg =
          new ZoneAwareCfg(
              List.of(new ZoneCfg("us-east", 2, 1, 1000), new ZoneCfg("us-west", 1, 1, 500)));
      final var partitioningCfg = new PartitioningCfg();
      partitioningCfg.setScheme(Scheme.ZONE_AWARE);
      partitioningCfg.setZoneAware(zoneAwareCfg);

      final var eastCfg = brokerCfg(eastDir, 2);
      eastCfg.getCluster().setClusterSize(3);
      eastCfg.getCluster().setReplicationFactor(2);
      eastCfg.getCluster().setZone("us-east");
      eastCfg.getCluster().setNodeId(0);
      eastCfg.getExperimental().setPartitioning(partitioningCfg);

      final var westCfg = brokerCfg(westDir, 2);
      westCfg.getCluster().setClusterSize(3);
      westCfg.getCluster().setReplicationFactor(2);
      westCfg.getCluster().setZone("us-west");
      westCfg.getCluster().setNodeId(0);
      westCfg.getExperimental().setPartitioning(partitioningCfg);

      final var eastTargets =
          Map.of(
              PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
              new PhysicalTenantRestoreTarget(eastCfg, TestRestorableBackupStore::new));
      final var westTargets =
          Map.of(
              PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
              new PhysicalTenantRestoreTarget(westCfg, TestRestorableBackupStore::new));

      final var eastRestore = new ClusterRestore(eastCfg, eastTargets, new SimpleMeterRegistry());
      final var westRestore = new ClusterRestore(westCfg, westTargets, new SimpleMeterRegistry());

      final Map<String, Map<Integer, PartitionRestore>> emptyBackupSelection =
          Map.of(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, Map.of());

      // when — whole-cluster restore with REQUIRE_EMPTY triggers recreateTopology on both nodes
      eastRestore.restore(emptyBackupSelection, REQUIRE_EMPTY, false, List.of());
      westRestore.restore(emptyBackupSelection, REQUIRE_EMPTY, false, List.of());

      // then — only the selected coordinator (us-east_0) recreates the topology file;
      // non-coordinator node 0 (us-west_0) must NOT write a conflicting topology file
      assertThat(eastDir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME)).exists();
      assertThat(westDir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME))
          .doesNotExist();
    }
  }

  /**
   * Which partitions a restore of one physical tenant touches. Getting this wrong is silent: the
   * restore reads the right tenant's backup store and writes the partitions somewhere else.
   */
  @Nested
  class PartitionRouting {

    @Test
    void shouldNotTouchAnotherTenantsPartitionsWhenRestoringOne(@TempDir final Path dir) {
      // given — two tenants with different partition counts
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 3));

      // when — restoring tenanta. It has no real backups, so this fails; the failure cleanup then
      // removes tenanta's own directory, which is scoped to the tenants this run targeted.
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection(OTHER_TENANT), REPLACE_SELECTED, false, List.of()))
          .isInstanceOf(Exception.class);

      // then — the default tenant's directory was never created. What makes this the regression
      // assertion: a restore that derived its partitions from the default tenant would have
      // created default/partitions/1, and the cleanup — scoped to tenanta — would have left it
      // behind for this check to find.
      assertThat(dir.resolve("default")).doesNotExist();
    }

    @Test
    void shouldPlacePartitionsAsTheWholeClusterDistributionDoes() {
      // given — a three-broker cluster whose default tenant holds 1 partition and tenanta 3
      final var configuration = brokerCfg(Path.of("/tmp/unused"), 1);
      configuration.getCluster().setClusterSize(3);
      configuration.getCluster().setReplicationFactor(1);
      final var tenantA = brokerCfg(Path.of("/tmp/unused"), 3);
      tenantA.getCluster().setClusterSize(3);
      tenantA.getCluster().setReplicationFactor(1);
      final var configurations = Map.of("default", configuration, OTHER_TENANT, tenantA);

      // when
      final var local =
          ClusterRestore.localPartitionsOf(configuration, configurations, OTHER_TENANT);

      // then — placement is round-robin over the cluster's whole sorted partition list, so
      // node 0 gets tenanta's partition 3 here. Generating tenanta's distribution on its own
      // would have given node 0 its partition 1, and the restore would write to the wrong broker.
      assertThat(local)
          .describedAs("tenanta partitions assigned to node 0 by the full distribution")
          .singleElement()
          .satisfies(
              partition -> {
                assertThat(partition.id().group()).isEqualTo(OTHER_TENANT);
                assertThat(partition.id().number()).isEqualTo(3);
              });
    }

    @Test
    void shouldSelectEveryPartitionOfTheTenantOnASingleBrokerCluster() {
      // given — one broker, so every partition of every tenant is local
      final var configuration = brokerCfg(Path.of("/tmp/unused"), 1);
      final var tenantA = brokerCfg(Path.of("/tmp/unused"), 3);
      final var configurations = Map.of("default", configuration, OTHER_TENANT, tenantA);

      // when
      final var local =
          ClusterRestore.localPartitionsOf(configuration, configurations, OTHER_TENANT);

      // then — the selected tenant's own partitions, by its own partition count, and none of the
      // default tenant's
      assertThat(local)
          .extracting(partition -> partition.id().group() + "/" + partition.id().number())
          .containsExactlyInAnyOrder(OTHER_TENANT + "/1", OTHER_TENANT + "/2", OTHER_TENANT + "/3");
    }
  }

  /**
   * What a restore of one tenant does to the topology file: nothing.
   *
   * <p>It has changed nothing the file describes — the restored tenant's partitions sit on the same
   * brokers as before — and only the coordinator writes it, so a coordinator-side rewrite would
   * reach the other brokers as a change to their own member state that they were not party to, and
   * they would shut down as inconsistent.
   */
  @Nested
  class PartialRestoreLeavesTheTopologyAlone {

    @Test
    void shouldNotWriteTheTopologyFileWhenRestoringASubset(@TempDir final Path dir)
        throws IOException {
      // given — a cluster of two tenants whose topology file already exists
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 1));
      clusterRestore.restoreTopologyFile();
      final var before = fileContent(dir);

      // when — one tenant is restored. It has no real backups, so the restore fails, but only
      // after the point where the topology file would have been written.
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection(OTHER_TENANT), REPLACE_SELECTED, false, List.of()))
          .isInstanceOf(Exception.class);

      // then — untouched, byte for byte
      assertThat(fileContent(dir)).isEqualTo(before);
    }

    @Test
    void shouldNotCreateATopologyFileWhenRestoringASubsetWithoutOne(@TempDir final Path dir) {
      // given — no topology file yet
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 1));

      // when
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection(OTHER_TENANT), REPLACE_SELECTED, false, List.of()))
          .isInstanceOf(Exception.class);

      // then — a partial run does not write one either; the brokers generate what they need on
      // boot, exactly as they do for a tenant that was never provisioned
      assertThat(dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME))
          .doesNotExist();
    }
  }

  /**
   * A tenant restored from a backup taken before the cluster was scaled up: the topology still
   * holds the scaled-up partitions, which have no data and must not be started or routed to.
   */
  @Nested
  class RestoredPartitionCount {

    private static final int SCALED_UP = 5;
    private static final int RESTORED = 3;

    @Test
    void shouldDropThePartitionsAboveTheRestoredCountFromTheGeneratedTopology(
        @TempDir final Path dir) throws IOException {
      // given - a topology generated for 5 partitions, restored from a backup with 3
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));

      // when
      clusterRestore.restoreTopologyFile(Map.of("default", RESTORED));

      // then
      assertThat(read(dir).partitionGroup("default").getMember(LOCAL_MEMBER).partitions().keySet())
          .containsExactlyInAnyOrder(1, 2, 3);
    }

    @Test
    void shouldGenerateTheTopologyForMorePartitionsThanConfiguredWhenTheBackupHoldsThem(
        @TempDir final Path dir) throws IOException {
      // given - the configuration still holds the partition count the cluster was created with,
      // while the backup was taken after the cluster was scaled up
      final var clusterRestore = clusterRestore(dir, Map.of("default", RESTORED));

      // when
      clusterRestore.restoreTopologyFile(Map.of("default", SCALED_UP));

      // then - the fresh topology holds every partition of the backup
      assertThat(read(dir).partitionGroup("default").getMember(LOCAL_MEMBER).partitions().keySet())
          .containsExactlyInAnyOrder(1, 2, 3, 4, 5);
    }

    @Test
    void shouldKeepEveryPartitionWhenTheBackupHoldsThemAll(@TempDir final Path dir)
        throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));

      // when
      clusterRestore.restoreTopologyFile(Map.of("default", SCALED_UP));

      // then
      assertThat(read(dir).partitionGroup("default").getMember(LOCAL_MEMBER).partitions().keySet())
          .containsExactlyInAnyOrder(1, 2, 3, 4, 5);
    }

    @Test
    void shouldUpdateTheExistingTopologyOfARestoredTenantOnly(@TempDir final Path dir)
        throws IOException {
      // given - a topology file of two tenants, both scaled up to 5 partitions, with routing
      final var clusterRestore =
          clusterRestore(dir, Map.of("default", SCALED_UP, OTHER_TENANT, SCALED_UP));
      clusterRestore.restoreTopologyFile();
      final var scaledUpRouting =
          new RoutingState(7, new AllPartitions(SCALED_UP), new HashMod(RESTORED));
      PersistedCurrentClusterConfiguration.ofFile(
              dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME),
              new ProtoBufSerializer())
          .update(
              read(dir)
                  .updatePartitionGroupConfig(
                      OTHER_TENANT, group -> group.setRoutingState(scaledUpRouting)));
      final var untouchedGroup = read(dir).partitionGroup("default");

      // when - the other tenant is restored from a backup with 3 partitions
      clusterRestore.updateTopologyFile(Map.of(OTHER_TENANT, RESTORED));

      // then - it holds and routes over 3 partitions, with message correlation unchanged
      final var updated = read(dir).partitionGroup(OTHER_TENANT);
      assertThat(updated.getMember(LOCAL_MEMBER).partitions().keySet())
          .containsExactlyInAnyOrder(1, 2, 3);
      assertThat(updated.routingState())
          .contains(new RoutingState(8, new AllPartitions(RESTORED), new HashMod(RESTORED)));
      // and - the tenant that was not restored is untouched
      assertThat(read(dir).partitionGroup("default")).isEqualTo(untouchedGroup);
    }

    @Test
    void shouldKeepTheMessageCorrelationOfAScaledUpGroup() {
      // given - scaled up from 2 to 5 partitions: messages still correlate over the original 2
      final var routing = new RoutingState(7, new AllPartitions(SCALED_UP), new HashMod(2));
      final var configuration =
          CurrentClusterConfiguration.init()
              .initPartitionGroup("default")
              .updatePartitionGroupConfig("default", group -> group.setRoutingState(routing));

      // when
      final var updated = ClusterRestore.withRoutingOver(configuration, Map.of("default", 3));

      // then
      assertThat(updated.partitionGroup("default").routingState())
          .contains(new RoutingState(8, new AllPartitions(3), new HashMod(2)));
    }

    @Test
    void shouldNotChangeTheRoutingWhenItAlreadyRoutesOverTheRestoredPartitions() {
      // given
      final var routing = new RoutingState(7, new AllPartitions(RESTORED), new HashMod(RESTORED));
      final var configuration =
          CurrentClusterConfiguration.init()
              .initPartitionGroup("default")
              .updatePartitionGroupConfig("default", group -> group.setRoutingState(routing));

      // when
      final var updated =
          ClusterRestore.withRoutingOver(configuration, Map.of("default", RESTORED));

      // then
      assertThat(updated).isEqualTo(configuration);
    }

    @Test
    void shouldRejectFewerPartitionsThanConfiguredWhenThereIsNoTopologyFile(
        @TempDir final Path dir) {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));

      // when / then - the restored count could not be applied, so nothing may be restored
      assertThatThrownBy(
              () ->
                  clusterRestore.requireTopologyOfTenantsWithFewerPartitions(
                      Map.of("default", backupsOf(RESTORED)), dir))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("[default]")
          .hasMessageContaining("does not exist");
    }

    @Test
    void shouldRejectFewerPartitionsThanConfiguredForATenantMissingFromTheTopology(
        @TempDir final Path dir) throws IOException {
      // given - a topology that only lists the default tenant
      clusterRestore(dir, Map.of("default", SCALED_UP)).restoreTopologyFile();
      final var clusterRestore =
          clusterRestore(dir, Map.of("default", SCALED_UP, OTHER_TENANT, SCALED_UP));

      // when / then
      assertThatThrownBy(
              () ->
                  clusterRestore.requireTopologyOfTenantsWithFewerPartitions(
                      Map.of(OTHER_TENANT, backupsOf(RESTORED)), dir))
          .isInstanceOf(IllegalStateException.class)
          .hasMessageContaining("[" + OTHER_TENANT + "]")
          .hasMessageContaining("does not list them");
    }

    @Test
    void shouldAcceptFewerPartitionsThanConfiguredWhenTheTopologyListsTheTenant(
        @TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));
      clusterRestore.restoreTopologyFile();

      // when / then
      assertThatCode(
              () ->
                  clusterRestore.requireTopologyOfTenantsWithFewerPartitions(
                      Map.of("default", backupsOf(RESTORED)), dir))
          .doesNotThrowAnyException();
    }

    @Test
    void shouldNotRequireATopologyWhenTheBackupHoldsTheConfiguredPartitions(
        @TempDir final Path dir) {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));

      // when / then - nothing to apply, so no topology is needed
      assertThatCode(
              () ->
                  clusterRestore.requireTopologyOfTenantsWithFewerPartitions(
                      Map.of("default", backupsOf(SCALED_UP)), dir))
          .doesNotThrowAnyException();
    }

    private static Map<Integer, PartitionRestore> backupsOf(final int partitionCount) {
      return IntStream.rangeClosed(1, partitionCount)
          .boxed()
          .collect(
              Collectors.toMap(
                  partition -> partition, partition -> PartitionRestore.ofBackups(1L)));
    }

    @Test
    void shouldLeaveTheTopologyAloneWhenThereIsNoFile(@TempDir final Path dir) throws IOException {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", SCALED_UP));

      // when
      clusterRestore.updateTopologyFile(Map.of("default", RESTORED));

      // then
      assertThat(dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME))
          .doesNotExist();
    }
  }

  /**
   * Whether a restore rewrites the topology file — extracted from {@link
   * ClusterRestore#restore(Map, ClusterRestore.TargetDataPolicy, boolean, List)} so its decision
   * table is testable directly, independent of whether a particular restore call happens to
   * succeed. It has to be: with {@link TestRestorableBackupStore} holding no real backups, every
   * {@code restore(...)} call in this file fails before reaching this decision, so a test that only
   * asserted through a full restore could never exercise the wrong branch of this decision — the
   * exact gap that let it ship wrong in the first place.
   */
  @Nested
  class TopologyRewriteDecision {

    @Test
    void shouldRewriteOnAFreshRestoreCoveringEveryTenant() {
      assertThat(ClusterRestore.shouldRewriteTopologyFile(REQUIRE_EMPTY, true)).isTrue();
    }

    @Test
    void shouldNotRewriteWhenReplacingTheOnlyConfiguredTenant() {
      // the exact bug this guards: --tenant-id=default on a single-tenant cluster. wholeCluster is
      // trivially true (the selection covers the cluster's only tenant), but this is a targeted
      // replacement (REPLACE_SELECTED) — it asked to replace one tenant, not rebuild the cluster —
      // and rewriting the whole topology file would discard whatever dynamic state (routing,
      // exporters, mode) the cluster had accumulated outside static configuration.
      assertThat(ClusterRestore.shouldRewriteTopologyFile(REPLACE_SELECTED, true)).isFalse();
    }

    @Test
    void shouldNotRewriteWhenTheImplicitDefaultCoversOnlyPartOfAMultiTenantCluster() {
      assertThat(ClusterRestore.shouldRewriteTopologyFile(REQUIRE_EMPTY, false)).isFalse();
    }

    @Test
    void shouldNotRewriteATargetedReplacementRegardlessOfCoverage() {
      assertThat(ClusterRestore.shouldRewriteTopologyFile(REPLACE_SELECTED, false)).isFalse();
    }
  }

  @Nested
  class RestoredMembersDecision {

    @Test
    void shouldStoreRestoredMembersOnAFreshRestoreCoveringEveryTenant() {
      // when
      final var store = ClusterRestore.shouldStoreRestoredMembers(REQUIRE_EMPTY, true);

      // then
      assertThat(store).isTrue();
    }

    @Test
    void shouldNotStoreRestoredMembersWhenReplacingTheOnlyConfiguredTenant() {
      // when
      final var store = ClusterRestore.shouldStoreRestoredMembers(REPLACE_SELECTED, true);

      // then
      assertThat(store).isFalse();
    }

    @Test
    void shouldNotStoreRestoredMembersWhenRestoringPartOfTheCluster() {
      // when
      final var store = ClusterRestore.shouldStoreRestoredMembers(REQUIRE_EMPTY, false);

      // then
      assertThat(store).isFalse();
    }

    @Test
    void shouldNotStoreRestoredMembersOnATargetedReplacement() {
      // when
      final var store = ClusterRestore.shouldStoreRestoredMembers(REPLACE_SELECTED, false);

      // then
      assertThat(store).isFalse();
    }
  }

  @Nested
  class TenantSelection {

    @Test
    void shouldRejectAPhysicalTenantTheClusterHasNoConfigurationFor(@TempDir final Path dir) {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));

      // when / then — there would be no backup store to read it from
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection("nosuchtenant"), REQUIRE_EMPTY, false, List.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("nosuchtenant")
          .hasMessageContaining("not configured");
    }

    @Test
    void shouldRejectAnEmptySelection(@TempDir final Path dir) {
      // given
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1));

      // when / then
      assertThatThrownBy(() -> clusterRestore.restore(Map.of(), REQUIRE_EMPTY, false, List.of()))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("at least one physical tenant");
    }

    @Test
    void shouldRejectASelectionOfBackupIdsTogetherWithATimeRange() {
      // when / then
      assertThatThrownBy(
              () -> new RestoreSelection(List.of(7L), Instant.parse("2026-01-01T10:00:00Z"), null))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Expected either backup ids or a time range, but got both");
      assertThatThrownBy(
              () -> new RestoreSelection(List.of(7L), null, Instant.parse("2026-01-01T12:00:00Z")))
          .isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Expected either backup ids or a time range, but got both");
    }

    @Test
    void shouldReplaceOnlyTheNamedTenantsData(@TempDir final Path dir) throws IOException {
      // given — a multi-tenant cluster where both tenants have data and a valid topology file on
      // disk, as a live cluster does
      final var clusterRestore = clusterRestore(dir, Map.of("default", 1, OTHER_TENANT, 1));
      clusterRestore.restoreTopologyFile();
      final var defaultData = Files.createDirectories(dir.resolve("default").resolve("partitions"));
      final var defaultFile = Files.createFile(defaultData.resolve("keep-me"));
      final var tenantData =
          Files.createDirectories(dir.resolve(OTHER_TENANT).resolve("partitions"));
      final var tenantFile = Files.createFile(tenantData.resolve("replace-me"));

      // when — naming one tenant. It has no real backups, so the restore fails, but only after
      // its data has been cleared.
      assertThatThrownBy(
              () ->
                  clusterRestore.restore(
                      selection(OTHER_TENANT), REPLACE_SELECTED, false, List.of()))
          .isInstanceOf(Exception.class);

      // then — the named tenant's data is gone, and nothing else is. Naming a tenant is asking to
      // replace it on a node whose other tenants are live, so an empty-directory requirement could
      // never be satisfied and their data must survive.
      assertThat(tenantFile).doesNotExist();
      assertThat(defaultFile).exists();
      assertThat(dir.resolve(PersistedCurrentClusterConfiguration.TOPOLOGY_FILE_NAME)).exists();
    }
  }
}
