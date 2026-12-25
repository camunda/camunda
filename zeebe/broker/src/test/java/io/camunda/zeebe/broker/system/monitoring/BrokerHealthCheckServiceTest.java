/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.monitoring;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.atomix.cluster.MemberId;
import io.atomix.primitive.partition.PartitionMetadata;
import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.system.partitions.ZeebePartition;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.camunda.zeebe.util.health.FailureListener;
import io.camunda.zeebe.util.health.HealthMonitorable;
import io.camunda.zeebe.util.health.HealthReport;
import io.camunda.zeebe.util.health.HealthStatus;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.Logger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class BrokerHealthCheckServiceTest {

  private static final String SECOND_PHYSICAL_TENANT = "tenant-2";

  private final MemberId member = MemberId.from("member-1");

  @RegisterExtension
  private final ControlledActorSchedulerExtension scheduler =
      new ControlledActorSchedulerExtension();

  @Test
  public void shouldNotBeReadyHealthyOrStartedBeforePartitionManagerIsRegistered() {
    // given
    final var healthCheckService = newHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);

    // when

    // ... no partition manager is registered

    // ... and we ask about the health status
    final var healthyActual = healthCheckService.isBrokerHealthy();
    final var startedActual = healthCheckService.isBrokerStarted();
    final var readyActual = healthCheckService.isBrokerReady();

    // then
    assertThat(healthyActual).isFalse();
    assertThat(startedActual).isFalse();
    assertThat(readyActual).isFalse();
  }

  @Test
  public void shouldThrowIllegalStateExceptionIfStatusIsUpdatedBeforePartitionsAreKnown() {
    // given
    final var healthCheckService = newHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);

    // when + then
    final var partitionId = new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 0);
    assertThatThrownBy(() -> healthCheckService.onBecameRaftFollower(partitionId, 0))
        .isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> healthCheckService.onBecameRaftLeader(partitionId, 0))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  public void shouldNotBeReadyUntilSystemPartitionIsInstalled() {
    // given a broker whose only physical tenant has installed its partition
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    final var systemPartitionId = new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);

    // when
    healthCheckService.registerSystemPartition(systemPartitionId);
    scheduler.workUntilDone();

    // then
    assertThat(healthCheckService.isBrokerReady()).isFalse();
  }

  @Test
  public void shouldBeReadyOnceSystemPartitionIsInstalled() {
    // given a broker whose only physical tenant has installed its partition
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    final var systemPartitionId = new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0);
    healthCheckService.registerSystemPartition(systemPartitionId);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);

    // when
    healthCheckService.onSystemPartitionInstalled(systemPartitionId);
    scheduler.workUntilDone();

    // then
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldNotCountSystemPartitionAsPhysicalTenant() {
    // given
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);

    // when
    healthCheckService.registerSystemPartition(
        new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0));
    scheduler.workUntilDone();

    // then no physical tenant has registered its partitions yet
    final var partitionId = new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1);
    assertThatThrownBy(() -> healthCheckService.onBecameRaftFollower(partitionId, 0))
        .isInstanceOf(IllegalStateException.class);
  }

  @Test
  public void shouldNotWaitForUnregisteredSystemPartition() {
    // given a ready broker apart from its system partition, which is not installed
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    final var systemPartitionId = new PartitionId(PartitionId.SYSTEM_PARTITION_GROUP, 0);
    healthCheckService.registerSystemPartition(systemPartitionId);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // when
    healthCheckService.unregisterSystemPartition(systemPartitionId);
    scheduler.workUntilDone();

    // then
    assertThat(healthCheckService.isBrokerReady()).isTrue();
    assertThat(healthCheckService.getHealthReport().children())
        .doesNotContainKey(ZeebePartition.componentName(systemPartitionId));
  }

  @Test
  public void shouldNotBeReadyUntilPartitionsFromAllPhysicalTenantsAreInstalled() {
    // given a broker started with one partition in each of two physical tenants. Each physical
    // tenant registers its own partitions, mirroring how PartitionManagerImpl#start does it.
    final var healthCheckService =
        newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.registerBootstrapPartitions(
        SECOND_PHYSICAL_TENANT, List.of(partition(SECOND_PHYSICAL_TENANT, 1)));
    scheduler.workUntilDone();

    // when only the second tenant's partition is installed
    healthCheckService.onBecameRaftLeader(new PartitionId(SECOND_PHYSICAL_TENANT, 1), 1);
    scheduler.workUntilDone();

    // then the broker is not ready: the default tenant's partition is still missing
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the default tenant's partition is installed too
    healthCheckService.onBecameRaftFollower(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // then the broker is ready, because every physical tenant's partition is installed
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldStayUnreadyWhenAPhysicalTenantRegistersAfterAnotherFinishedInstalling() {
    // given a broker where the default tenant registers and fully installs its partition before a
    // second physical tenant comes up. This is the ordering that a naive "all installed" latch gets
    // wrong: it would freeze on the first completion.
    final var healthCheckService =
        newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    scheduler.workUntilDone();
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // when a second physical tenant registers its not-yet-installed partition
    healthCheckService.registerBootstrapPartitions(
        SECOND_PHYSICAL_TENANT, List.of(partition(SECOND_PHYSICAL_TENANT, 1)));
    scheduler.workUntilDone();

    // then the broker is no longer ready: it must wait for the new tenant's partition
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the second tenant's partition is installed
    healthCheckService.onBecameRaftLeader(new PartitionId(SECOND_PHYSICAL_TENANT, 1), 1);
    scheduler.workUntilDone();

    // then the broker is ready again
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldNotBeReadyWhileAnExpectedPhysicalTenantNeverRegistered() {
    // given a broker configured with two physical tenants, but only the default tenant comes up and
    // installs its partition; the second tenant never registers (e.g. its startup stalled).
    final var healthCheckService =
        newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // when + then the broker must not report ready: a configured tenant is entirely unaccounted
    // for, so an "all known partitions installed" check alone would falsely pass.
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the missing tenant finally registers and installs its partition
    healthCheckService.registerBootstrapPartitions(
        SECOND_PHYSICAL_TENANT, List.of(partition(SECOND_PHYSICAL_TENANT, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(SECOND_PHYSICAL_TENANT, 1), 1);
    scheduler.workUntilDone();

    // then the broker becomes ready
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldBeReadyWhenAnExpectedPhysicalTenantHasNoLocalPartitions() {
    // given a broker with two physical tenants where the second tenant has no partitions on this
    // node, so it registers an empty set
    final var healthCheckService =
        newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.registerBootstrapPartitions(SECOND_PHYSICAL_TENANT, List.of());
    scheduler.workUntilDone();

    // when the default tenant's only partition is installed
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // then the broker is ready: the second tenant started and simply had nothing to install
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldNeverBeReadyWhenRefused() {
    // given
    final var healthCheckService = newHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    healthCheckService.refuse();

    // when everything else that readiness needs is there
    scheduler.submitActor(healthCheckService);
    healthCheckService.setBrokerStarted();
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // then
    assertThat(healthCheckService.isBrokerReady()).isFalse();
  }

  @Test
  public void shouldNotLogBrokerReadyWhileAnExpectedPhysicalTenantNeverRegistered() {
    // given a broker with two physical tenants where only the default tenant registers and fully
    // installs its partition; "all known partitions installed" is true but the broker is not ready
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger("io.camunda.zeebe.broker.system");
    recorder.start();
    logger.addAppender(recorder);
    try {
      final var healthCheckService =
          newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
      healthCheckService.registerBootstrapPartitions(
          DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
      scheduler.workUntilDone();

      // when the default tenant's only partition is installed
      healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
      scheduler.workUntilDone();

      // then the broker must not announce readiness: a configured tenant has not registered yet
      assertThat(healthCheckService.isBrokerReady()).isFalse();
      assertThat(recorder.getAppendedEvents())
          .noneSatisfy(
              event -> assertThat(event.getMessage().getFormattedMessage()).contains("ready"));
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
  }

  @Test
  public void shouldLogBrokerReadyOnceWhenEveryPhysicalTenantIsInstalled() {
    // given a broker with two physical tenants
    final var recorder = new RecordingAppender();
    final var logger = (Logger) LogManager.getLogger("io.camunda.zeebe.broker.system");
    recorder.start();
    logger.addAppender(recorder);
    try {
      final var healthCheckService =
          newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
      healthCheckService.registerBootstrapPartitions(
          DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
      healthCheckService.registerBootstrapPartitions(
          SECOND_PHYSICAL_TENANT, List.of(partition(SECOND_PHYSICAL_TENANT, 1)));
      scheduler.workUntilDone();

      // when every tenant's partition is installed
      healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
      healthCheckService.onBecameRaftLeader(new PartitionId(SECOND_PHYSICAL_TENANT, 1), 1);
      scheduler.workUntilDone();

      // then the broker logs that it is ready exactly once
      assertThat(healthCheckService.isBrokerReady()).isTrue();
      assertThat(recorder.getAppendedEvents())
          .filteredOn(event -> event.getMessage().getFormattedMessage().contains("Broker is ready"))
          .hasSize(1);
    } finally {
      logger.removeAppender(recorder);
      recorder.stop();
    }
  }

  @Test
  public void shouldRemovePartitionsFromTheHealthTreeWhenTheTenantUnregisters() {
    // given a tenant with two bootstrap partitions, one of which registers a real health
    // component while the other is left as the monitorComponent placeholder - counted as unknown,
    // which reads unhealthy, and so drags the whole tree down
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    final var registered = new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1);
    final var placeholder = new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 2);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID,
        List.of(
            partition(DEFAULT_PHYSICAL_TENANT_ID, 1), partition(DEFAULT_PHYSICAL_TENANT_ID, 2)));
    healthCheckService.registerMonitoredPartition(
        registered.number(), healthyComponent(ZeebePartition.componentName(registered)));
    scheduler.workUntilDone();
    assertThat(healthCheckService.getHealthReport().children())
        .containsOnlyKeys(
            ZeebePartition.componentName(registered), ZeebePartition.componentName(placeholder));
    assertThat(healthCheckService.getHealthReport().getStatus()).isEqualTo(HealthStatus.UNHEALTHY);

    // when the tenant's partition manager stops as part of a mode transition
    healthCheckService.unregisterPhysicalTenant(DEFAULT_PHYSICAL_TENANT_ID);
    scheduler.workUntilDone();

    // then both nodes go with it. The placeholder is the one entry nothing else ever removes, so
    // without this it would keep the broker unhealthy for the rest of its life
    assertThat(healthCheckService.getHealthReport().children()).isEmpty();
  }

  @Test
  public void shouldBeReadyWhenRecoveringPartitionsAreRegistered() {
    // given a broker whose only physical tenant starts in recovery mode. Recovery partitions never
    // join Raft, so readiness cannot come from onBecameRaftLeader/Follower; registering them as
    // recovering is the only installation signal.
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);

    // when the recovery partition manager registers its local partitions
    healthCheckService.registerRecoveringPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    scheduler.workUntilDone();

    // then the broker is ready without any Raft role events
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldBeReadyWhenRecoveringTenantOverridesAStillInstallingBootstrapPartition() {
    // given a tenant that was still installing a bootstrap partition (e.g. processing mode was
    // stopped for a mode transition before the partition joined Raft, and its manager never
    // unregisters its own tenant on stop)
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    scheduler.workUntilDone();

    // when the tenant enters recovery mode with no local partitions to recover this time (e.g.
    // partition distribution changed), leaving the earlier still-installing partition unaccounted
    // for in the new registration
    healthCheckService.registerRecoveringPartitions(DEFAULT_PHYSICAL_TENANT_ID, List.of());
    scheduler.workUntilDone();

    // then the broker is ready: the stale still-installing entry must not survive the mode
    // transition and block readiness, contradicting recovery's "ready even with nothing to
    // recover" contract
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldBeReadyWhenRecoveringTenantHasNoLocalPartitions() {
    // given a broker whose only physical tenant recovers with no partitions on this node
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);

    // when the recovery partition manager registers an empty partition set
    healthCheckService.registerRecoveringPartitions(DEFAULT_PHYSICAL_TENANT_ID, List.of());
    scheduler.workUntilDone();

    // then the broker is ready: the tenant started and simply had nothing to recover
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldNotBeReadyUntilRecoveringTenantRegisters() {
    // given a broker with two physical tenants: the default tenant runs in processing mode and
    // fully installs its partition, while the second tenant is in recovery mode
    final var healthCheckService =
        newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID, SECOND_PHYSICAL_TENANT);
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // then the broker is not ready while the recovering tenant is unaccounted for
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the recovering tenant registers its partitions
    healthCheckService.registerRecoveringPartitions(
        SECOND_PHYSICAL_TENANT, List.of(new PartitionId(SECOND_PHYSICAL_TENANT, 1)));
    scheduler.workUntilDone();

    // then the broker is ready: processing and recovering tenants both accounted for
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  @Test
  public void shouldRequireReinstallationAfterPhysicalTenantIsUnregistered() {
    // given a broker whose only tenant was ready in recovery mode and then exits recovery: the
    // recovery manager unregisters the tenant on stop, so the stale "installed" marks from
    // recovery must not carry over into processing mode
    final var healthCheckService = newStartedHealthCheckService(DEFAULT_PHYSICAL_TENANT_ID);
    healthCheckService.registerRecoveringPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    scheduler.workUntilDone();
    assertThat(healthCheckService.isBrokerReady()).isTrue();

    // when the recovery manager stops and unregisters the tenant
    healthCheckService.unregisterPhysicalTenant(DEFAULT_PHYSICAL_TENANT_ID);
    scheduler.workUntilDone();

    // then the broker is no longer ready
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the processing partition manager re-registers the same partition as a bootstrap
    // partition
    healthCheckService.registerBootstrapPartitions(
        DEFAULT_PHYSICAL_TENANT_ID, List.of(partition(DEFAULT_PHYSICAL_TENANT_ID, 1)));
    scheduler.workUntilDone();

    // then readiness waits for the partition to actually rejoin Raft
    assertThat(healthCheckService.isBrokerReady()).isFalse();

    // when the partition rejoins Raft
    healthCheckService.onBecameRaftLeader(new PartitionId(DEFAULT_PHYSICAL_TENANT_ID, 1), 1);
    scheduler.workUntilDone();

    // then the broker is ready again
    assertThat(healthCheckService.isBrokerReady()).isTrue();
  }

  private BrokerHealthCheckService newHealthCheckService(final String... expectedPhysicalTenants) {
    return new BrokerHealthCheckService(
        member, new HealthTreeMetrics(new SimpleMeterRegistry()), Set.of(expectedPhysicalTenants));
  }

  private BrokerHealthCheckService newStartedHealthCheckService(
      final String... expectedPhysicalTenants) {
    final var healthCheckService = newHealthCheckService(expectedPhysicalTenants);
    scheduler.submitActor(healthCheckService);
    healthCheckService.setBrokerStarted();
    scheduler.workUntilDone();
    return healthCheckService;
  }

  private static HealthMonitorable healthyComponent(final String componentName) {
    return new HealthMonitorable() {
      @Override
      public String componentName() {
        return componentName;
      }

      @Override
      public HealthReport getHealthReport() {
        return HealthReport.healthy(this);
      }

      @Override
      public void addFailureListener(final FailureListener failureListener) {}

      @Override
      public void removeFailureListener(final FailureListener failureListener) {}
    };
  }

  private static PartitionMetadata partition(final String partitionGroup, final int partitionId) {
    final var owner = MemberId.from("member-1");
    return new PartitionMetadata(
        new PartitionId(partitionGroup, partitionId), Set.of(owner), Map.of(owner, 1), 1, owner);
  }
}
