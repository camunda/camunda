/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.MemberId;
import io.camunda.application.Profile;
import io.camunda.application.commons.CommonsModuleConfiguration;
import io.camunda.application.commons.clustering.AtomixClusterConfiguration.ClusterAndGossiper;
import io.camunda.application.initializers.WebappsConfigurationInitializer;
import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.identity.IdentityModuleConfiguration;
import io.camunda.webapp.WebappModuleConfiguration;
import io.camunda.webapps.WebappsModuleConfiguration;
import io.camunda.zeebe.broker.BrokerModuleConfiguration;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.gossip.GossipClusterMembers;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.gateway.GatewayModuleConfiguration;
import io.camunda.zeebe.qa.util.actuator.HealthActuator;
import io.camunda.zeebe.qa.util.cluster.TestApplication;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestMembership;
import io.camunda.zeebe.qa.util.cluster.TestSpringApplication;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneGateway;
import io.camunda.zeebe.qa.util.cluster.TestZeebePort;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.stream.Stream;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Checks what the brokers see of the type and supported set of every member: the other brokers, a
 * standalone gateway, and a process that runs only the web applications.
 */
@ZeebeIntegration
final class ClusterMembersIT {

  private static final MemberId FIRST_BROKER_ID = MemberId.from("0");
  private static final MemberId SECOND_BROKER_ID = MemberId.from("1");
  private static final MemberId GATEWAY_ID = MemberId.from("gateway-0");
  private static final MemberId WEBAPPS_ID = MemberId.from("webapps");

  @TestZeebe(autoStart = false)
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(2)
          .withReplicationFactor(2)
          .withEmbeddedGateway(false)
          .withGatewaysCount(1)
          .build();

  @TestZeebe(autoStart = false)
  private final WebappsProcess webapps = new WebappsProcess(cluster, WEBAPPS_ID);

  private final List<SeenMembers> seenMembers = new ArrayList<>();

  @AfterEach
  void tearDown() {
    CloseHelper.closeAll(seenMembers);
  }

  @Test
  void shouldShowEveryMemberWithItsTypeAndSupportedSetFromItsFirstAppearance() {
    // given
    startBrokers();
    final var seenByBrokers = recordOnEveryBroker();

    // when
    gateway().start();
    webapps.start();

    // then
    final var expected =
        Map.of(
            FIRST_BROKER_ID,
            member(FIRST_BROKER_ID.id(), MemberType.BROKER),
            SECOND_BROKER_ID,
            member(SECOND_BROKER_ID.id(), MemberType.BROKER),
            GATEWAY_ID,
            member(GATEWAY_ID.id(), MemberType.GATEWAY),
            WEBAPPS_ID,
            member(WEBAPPS_ID.id(), MemberType.GATEWAY));
    seenByBrokers.forEach(
        seen ->
            Awaitility.await("until %s sees every member".formatted(seen.brokerId))
                .untilAsserted(() -> assertThat(seen.latest()).isEqualTo(expected)));
    seenByBrokers.forEach(
        seen -> {
          assertThat(seen.allOf(GATEWAY_ID)).containsOnly(expected.get(GATEWAY_ID));
          assertThat(seen.allOf(WEBAPPS_ID)).containsOnly(expected.get(WEBAPPS_ID));
        });
  }

  @Test
  void shouldShowARestartedBrokerWithItsTypeAndSupportedSetFromItsFirstAppearance() {
    // given
    startBrokers();
    final var firstBroker = cluster.brokers().get(FIRST_BROKER_ID);
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    secondBroker.stop();
    awaitOn(
        firstBroker,
        "until the first broker no longer sees the stopped broker",
        members -> assertThat(members).doesNotContainKey(SECOND_BROKER_ID));
    final var seenByFirstBroker = recordOn(firstBroker);

    // when
    secondBroker.start();

    // then
    final var expected = member(SECOND_BROKER_ID.id(), MemberType.BROKER);
    Awaitility.await("until the first broker sees the restarted broker")
        .untilAsserted(
            () -> assertThat(seenByFirstBroker.latest()).containsEntry(SECOND_BROKER_ID, expected));
    assertThat(seenByFirstBroker.allOf(SECOND_BROKER_ID)).containsOnly(expected);
  }

  @Test
  void shouldShowARestartedGatewayWithItsTypeAndSupportedSetFromItsFirstAppearance() {
    // given
    startBrokers();
    gateway().start();
    final var expected = member(GATEWAY_ID.id(), MemberType.GATEWAY);
    awaitOnEveryBroker(
        "until every broker sees the gateway",
        members -> assertThat(members).containsEntry(GATEWAY_ID, expected));
    gateway().stop();
    awaitOnEveryBroker(
        "until no broker sees the stopped gateway",
        members -> assertThat(members).doesNotContainKey(GATEWAY_ID));
    final var seenByBrokers = recordOnEveryBroker();

    // when
    gateway().start();

    // then
    seenByBrokers.forEach(
        seen -> {
          Awaitility.await("until %s sees the restarted gateway".formatted(seen.brokerId))
              .untilAsserted(() -> assertThat(seen.latest()).containsEntry(GATEWAY_ID, expected));
          assertThat(seen.allOf(GATEWAY_ID)).containsOnly(expected);
        });
  }

  @Test
  void shouldHaveOnlyTheGossiperOfItsClusterInEveryProcess() {
    // given
    startBrokers();
    gateway().start();
    webapps.start();
    final List<TestApplication<?>> processes =
        Stream.concat(cluster.nodes().values().stream(), Stream.of(webapps)).toList();

    for (final var process : processes) {
      // when - Spring returns the bean of a type only if it is the only one of that type
      final var gossiper = process.bean(ClusterGossiper.class);

      // then
      assertThat(gossiper)
          .as("the gossiper of %s", process.nodeId())
          .isSameAs(process.bean(ClusterAndGossiper.class).gossiper());
    }
  }

  /**
   * Starts only the brokers, so that the test can watch them before the other processes join. They
   * start all at once, like {@link TestCluster#start()} does, because a broker of a new cluster
   * finishes starting only once it reaches the other brokers. Like it, they get two minutes.
   */
  private void startBrokers() {
    final var executor = Executors.newVirtualThreadPerTaskExecutor();
    try {
      final var started =
          cluster.brokers().values().stream()
              .map(broker -> CompletableFuture.runAsync(broker::start, executor))
              .toArray(CompletableFuture[]::new);
      CompletableFuture.allOf(started).orTimeout(2, TimeUnit.MINUTES).join();
    } finally {
      // not close(), which would wait for a broker that never finishes starting, and keep the
      // teardown from stopping the cluster
      executor.shutdownNow();
    }
  }

  private List<SeenMembers> recordOnEveryBroker() {
    return cluster.brokers().values().stream().map(this::recordOn).toList();
  }

  private SeenMembers recordOn(final TestStandaloneBroker broker) {
    final var seen = new SeenMembers(broker);
    seenMembers.add(seen);
    return seen;
  }

  private void awaitOnEveryBroker(
      final String description, final Consumer<Map<MemberId, ClusterMember>> assertion) {
    cluster.brokers().values().forEach(broker -> awaitOn(broker, description, assertion));
  }

  private static void awaitOn(
      final TestStandaloneBroker broker,
      final String description,
      final Consumer<Map<MemberId, ClusterMember>> assertion) {
    try (final var members = membersOf(broker)) {
      Awaitility.await("%s (%s)".formatted(description, broker.nodeId()))
          .untilAsserted(() -> assertion.accept(members.snapshot()));
    }
  }

  private TestStandaloneGateway gateway() {
    return cluster.gateways().get(GATEWAY_ID);
  }

  private static GossipClusterMembers membersOf(final TestStandaloneBroker broker) {
    return new GossipClusterMembers(
        broker.bean(AtomixCluster.class).getMembershipService(),
        broker.bean(ClusterGossiper.class));
  }

  private static ClusterMember member(final String id, final MemberType type) {
    return new ClusterMember(
        MemberId.from(id), type, Optional.of(ClusterBehavior.supportedByThisBinary()));
  }

  /** Records what a broker sees of the cluster members, each time they change. */
  private static final class SeenMembers implements AutoCloseable {

    private final MemberId brokerId;
    private final GossipClusterMembers members;
    private final List<Map<MemberId, ClusterMember>> seen = new CopyOnWriteArrayList<>();

    private SeenMembers(final TestStandaloneBroker broker) {
      brokerId = broker.nodeId();
      members = membersOf(broker);
      members.subscribe(Runnable::run, () -> seen.add(members.snapshot()));
    }

    /**
     * Returns the last recorded change, not what the broker sees right now: the broker lists a new
     * member before it tells the listeners about it, so waiting on what it sees right now could end
     * before {@link #allOf} has the member.
     */
    private Map<MemberId, ClusterMember> latest() {
      return seen.isEmpty() ? Map.of() : seen.getLast();
    }

    /** Returns how the broker saw the given member, in every change that included it. */
    private List<ClusterMember> allOf(final MemberId memberId) {
      return seen.stream()
          .filter(snapshot -> snapshot.containsKey(memberId))
          .map(snapshot -> snapshot.get(memberId))
          .toList();
    }

    @Override
    public void close() {
      members.close();
    }
  }

  /**
   * A process with only the {@code operate}, {@code tasklist} and {@code admin} profiles, on an
   * in-memory H2 database. It can't run without secondary storage, because basic authentication
   * refuses to start without it. It loads the same modules as {@code StandaloneCamunda}, of which
   * the broker and gateway modules stay off without their profiles.
   */
  private static final class WebappsProcess extends TestSpringApplication<WebappsProcess> {

    private WebappsProcess(final TestCluster cluster, final MemberId memberId) {
      super(
          CommonsModuleConfiguration.class,
          WebappModuleConfiguration.class,
          IdentityModuleConfiguration.class,
          WebappsModuleConfiguration.class,
          BrokerModuleConfiguration.class,
          GatewayModuleConfiguration.class);
      withAdditionalProfile(Profile.OPERATE);
      withAdditionalProfile(Profile.TASKLIST);
      withAdditionalProfile(Profile.ADMIN);
      withAdditionalProfile(Profile.CONSOLIDATED_AUTH);
      withAdditionalInitializer(new WebappsConfigurationInitializer());

      final var clusterConfig = unifiedConfig.getCluster();
      clusterConfig.setName(cluster.name());
      clusterConfig.setGatewayId(memberId.id());
      clusterConfig.getNetwork().getInternalApi().setPort(reservePort());
      clusterConfig.setInitialContactPoints(
          cluster.brokers().values().stream()
              .map(broker -> broker.address(TestZeebePort.CLUSTER))
              .toList());
      TestMembership.configureFastMembership(clusterConfig.getMembership());
      final var secondaryStorage = unifiedConfig.getData().getSecondaryStorage();
      secondaryStorage.setType(SecondaryStorageType.rdbms);
      secondaryStorage
          .getRdbms()
          .setUrl(
              "jdbc:h2:mem:webapps-%s;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
                  .formatted(UUID.randomUUID()));
      secondaryStorage.getRdbms().setUsername("sa");
      secondaryStorage.getRdbms().setPassword("");
      unifiedConfig.getSecurity().getAuthentication().setUnprotectedApi(true);
      unifiedConfig.getSecurity().getAuthorizations().setEnabled(false);
    }

    @Override
    public WebappsProcess self() {
      return this;
    }

    @Override
    public MemberId nodeId() {
      return MemberId.from(unifiedConfig.getCluster().getGatewayId());
    }

    @Override
    public boolean isGateway() {
      return false;
    }

    @Override
    public HealthActuator healthActuator() {
      return new HealthActuator.NoopHealthActuator();
    }
  }
}
