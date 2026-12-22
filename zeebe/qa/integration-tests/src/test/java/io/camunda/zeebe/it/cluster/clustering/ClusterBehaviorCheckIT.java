/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import feign.FeignException;
import io.atomix.cluster.AtomixCluster;
import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.cluster.gossip.ClusterGossiper;
import io.camunda.zeebe.clusterbehavior.CapabilityCatalog;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.gossip.GossipClusterMembers;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.clusterbehavior.members.ClusterMember;
import io.camunda.zeebe.clusterbehavior.members.MemberType;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Named;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Checks that a broker refuses to start if its binary misses a capability of its local view, and
 * starts as before otherwise.
 *
 * <p>A refused broker does not join the cluster configuration, so a new cluster with a refused
 * broker never finishes starting. Each test of a refused broker therefore starts a cluster first,
 * then restarts one broker with a view that its binary doesn't support.
 */
@ZeebeIntegration
final class ClusterBehaviorCheckIT {

  private static final MemberId FIRST_BROKER_ID = MemberId.from("0");
  private static final MemberId SECOND_BROKER_ID = MemberId.from("1");

  @TempDir private Path directory;

  @TestZeebe(autoStart = false)
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(2)
          .withReplicationFactor(2)
          .withEmbeddedGateway(false)
          .build();

  @BeforeEach
  void setUp() throws IOException {
    // the brokers keep their data on a stop, so that a test can change it before the next start
    for (final var broker : cluster.brokers().values()) {
      final var workingDirectory = directory.resolve(broker.nodeId().id());
      Files.createDirectories(workingDirectory.resolve(DataCfg.DEFAULT_DIRECTORY));
      broker.withWorkingDirectory(workingDirectory);
    }
  }

  @Test
  void shouldNotBeReadyAndLeaveTheDataAsItWasWhenRefused() throws IOException {
    // given
    cluster.start().await(TestHealthProbe.READY);
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    secondBroker.stop();
    writeView(secondBroker, viewThatThisBinaryDoesNotSupport());
    final var dataBefore = filesIn(dataDirectoryOf(secondBroker));

    // when
    secondBroker.start().await(TestHealthProbe.STARTED);

    // then
    assertThatThrownBy(() -> secondBroker.probe(TestHealthProbe.READY))
        .isInstanceOf(FeignException.ServiceUnavailable.class);
    secondBroker.stop();
    assertThat(filesIn(dataDirectoryOf(secondBroker))).isEqualTo(dataBefore);
  }

  @Test
  void shouldReportThatARefusedBrokerIsLive() throws IOException, InterruptedException {
    // given
    cluster.start().await(TestHealthProbe.READY);
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    secondBroker.stop();
    writeView(secondBroker, viewThatThisBinaryDoesNotSupport());

    // when
    secondBroker.start().await(TestHealthProbe.STARTED);

    // then - queried directly, since the LIVE probe of the test utilities queries the status group
    assertThat(statusCodeOf(secondBroker.actuatorUri("health", "liveness"))).isEqualTo(200);
  }

  @Test
  void shouldShowARefusedBrokerToItsPeersWithItsTypeAndSupportedSet() throws IOException {
    // given
    cluster.start().await(TestHealthProbe.READY);
    final var firstBroker = cluster.brokers().get(FIRST_BROKER_ID);
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    secondBroker.stop();
    awaitOn(
        firstBroker,
        "until the first broker no longer sees the stopped broker",
        members -> assertThat(members).doesNotContainKey(SECOND_BROKER_ID));
    writeView(secondBroker, viewThatThisBinaryDoesNotSupport());

    // when
    secondBroker.start().await(TestHealthProbe.STARTED);

    // then
    final var expected =
        new ClusterMember(
            SECOND_BROKER_ID,
            MemberType.BROKER,
            Optional.of(ClusterBehavior.supportedByThisBinary()));
    awaitOn(
        firstBroker,
        "until the first broker sees the refused broker",
        members -> assertThat(members).containsEntry(SECOND_BROKER_ID, expected));
  }

  /**
   * A test can't start the refused broker with another binary, which is how an operator would fix
   * it. So it changes the view on disk to one that the binary supports instead.
   */
  @Test
  void shouldStartAsBeforeOnceTheBinarySupportsTheViewOfARefusedBroker() throws IOException {
    // given
    cluster.start().await(TestHealthProbe.READY);
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    secondBroker.stop();
    writeView(secondBroker, viewThatThisBinaryDoesNotSupport());
    secondBroker.start().await(TestHealthProbe.STARTED);
    secondBroker.stop();

    // when
    writeView(secondBroker, ClusterBehavior.supportedByThisBinary());
    secondBroker.start();

    // then
    cluster.await(TestHealthProbe.READY);
  }

  @ParameterizedTest
  @MethodSource("viewsThatThisBinarySupports")
  void shouldStartWhenTheBinarySupportsTheView(final ViewSetup view) throws IOException {
    // given
    view.writeTo(dataDirectoryOf(cluster.brokers().get(FIRST_BROKER_ID)));

    // when
    cluster.start();

    // then
    cluster.await(TestHealthProbe.READY);
  }

  private static Stream<Named<ViewSetup>> viewsThatThisBinarySupports() {
    final var supported = ClusterBehavior.supportedByThisBinary();
    final var version = supported.behaviorVersion();
    final var higherVersion = new SemanticVersion(version.major() + 1, 0, 0, null, null);
    return Stream.<Named<ViewSetup>>of(
        Named.of("no view file", dataDirectory -> {}),
        Named.of(
            "an empty view",
            dataDirectory -> new LocalViewFile(dataDirectory).write(ClusterBehavior.empty())),
        Named.of(
            "the supported set with a higher behavior version",
            dataDirectory ->
                new LocalViewFile(dataDirectory)
                    .write(ClusterBehavior.of(higherVersion, CapabilityCatalog.values()))),
        Named.of(
            "a view file that can't be read",
            dataDirectory ->
                Files.writeString(
                    dataDirectory.resolve(".cluster-behavior.meta"),
                    "not a view",
                    StandardCharsets.UTF_8)));
  }

  private static ClusterBehavior viewThatThisBinaryDoesNotSupport() {
    final var supported = ClusterBehavior.supportedByThisBinary();
    return ClusterBehavior.ofOrdinals(
        supported.behaviorVersion(), supported.lastSupportedCapability() + 1);
  }

  private static void writeView(final TestStandaloneBroker broker, final ClusterBehavior view)
      throws IOException {
    new LocalViewFile(dataDirectoryOf(broker)).write(view);
  }

  private static Path dataDirectoryOf(final TestStandaloneBroker broker) {
    return broker.getWorkingDirectory().resolve(DataCfg.DEFAULT_DIRECTORY);
  }

  private static int statusCodeOf(final URI uri) throws IOException, InterruptedException {
    try (final var client = HttpClient.newHttpClient()) {
      return client
          .send(HttpRequest.newBuilder(uri).GET().build(), BodyHandlers.discarding())
          .statusCode();
    }
  }

  /** Every file and directory below the given one, with the size and change time of each file. */
  private static Map<Path, String> filesIn(final Path directory) throws IOException {
    try (final var paths = Files.walk(directory)) {
      return paths.collect(
          Collectors.toMap(directory::relativize, ClusterBehaviorCheckIT::describe));
    }
  }

  private static String describe(final Path path) {
    try {
      return Files.isDirectory(path)
          ? "directory"
          : Files.size(path) + " bytes, changed at " + Files.getLastModifiedTime(path);
    } catch (final IOException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void awaitOn(
      final TestStandaloneBroker broker,
      final String description,
      final Consumer<Map<MemberId, ClusterMember>> assertion) {
    try (final var members =
        new GossipClusterMembers(
            broker.bean(AtomixCluster.class).getMembershipService(),
            broker.bean(ClusterGossiper.class))) {
      Awaitility.await(description).untilAsserted(() -> assertion.accept(members.snapshot()));
    }
  }

  @FunctionalInterface
  private interface ViewSetup {
    void writeTo(Path dataDirectory) throws IOException;
  }
}
