/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.atomix.cluster.MemberId;
import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.qa.util.cluster.TestCluster;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.util.SemanticVersion;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Checks that the brokers share their local view of the enabled capabilities. */
@ZeebeIntegration
final class LocalViewGossipIT {

  private static final MemberId FIRST_BROKER_ID = MemberId.from("0");
  private static final MemberId SECOND_BROKER_ID = MemberId.from("1");

  @TempDir private Path firstBrokerDirectory;

  @TestZeebe(autoStart = false)
  private final TestCluster cluster =
      TestCluster.builder()
          .withBrokersCount(2)
          .withReplicationFactor(2)
          .withEmbeddedGateway(false)
          .build();

  @Test
  void shouldGrowTheViewOfABrokerToTheGreaterViewOfAnotherBroker() throws IOException {
    // given - the second broker has no view file, so its view is empty
    final var greaterView = ClusterBehavior.of(new SemanticVersion(8, 11, 0, null, null));
    final var firstDataDirectory =
        Files.createDirectories(firstBrokerDirectory.resolve(DataCfg.DEFAULT_DIRECTORY));
    new LocalViewFile(firstDataDirectory).write(greaterView);
    cluster.brokers().get(FIRST_BROKER_ID).withWorkingDirectory(firstBrokerDirectory);

    // when
    cluster.start();

    // then
    final var secondBroker = cluster.brokers().get(SECOND_BROKER_ID);
    final var secondViewFile =
        new LocalViewFile(secondBroker.getWorkingDirectory().resolve(DataCfg.DEFAULT_DIRECTORY));
    Awaitility.await("until the second broker writes the view of the first broker to its file")
        .untilAsserted(() -> assertThat(secondViewFile.read()).isEqualTo(greaterView));
  }
}
