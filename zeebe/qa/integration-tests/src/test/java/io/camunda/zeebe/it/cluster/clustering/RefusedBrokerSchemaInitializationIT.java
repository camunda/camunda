/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.it.cluster.clustering;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.configuration.data.SecondaryStorage.SecondaryStorageType;
import io.camunda.zeebe.broker.system.configuration.DataCfg;
import io.camunda.zeebe.clusterbehavior.ClusterBehavior;
import io.camunda.zeebe.clusterbehavior.localview.LocalViewFile;
import io.camunda.zeebe.qa.util.cluster.TestHealthProbe;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneBroker;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * A broker that refused to start never learns whether a tenant is recovering. When every broker
 * refused, it must still leave the secondary storage schema alone, since creating it could block
 * the restore of a recovering tenant.
 *
 * <p>The only broker of the cluster is refused, so no broker publishes its partitions. The schema
 * is dropped while the broker is down, so any schema it has after the restart was created by that
 * restart. The database is an in-memory H2 database that outlives the restart.
 */
@ZeebeIntegration
final class RefusedBrokerSchemaInitializationIT {

  /** Longer than the 5 s that the schema check waits for the cluster before it gives up. */
  private static final Duration PAST_THE_DISCOVERY_GRACE = Duration.ofSeconds(8);

  private final String url =
      "jdbc:h2:mem:refused-broker-schema-%s;DB_CLOSE_DELAY=-1;MODE=PostgreSQL"
          .formatted(UUID.randomUUID());

  @TestZeebe
  private final TestStandaloneBroker broker =
      new TestStandaloneBroker()
          .withSecondaryStorageType(SecondaryStorageType.rdbms)
          .withUnifiedConfig(
              cfg -> {
                final var rdbms = cfg.getData().getSecondaryStorage().getRdbms();
                rdbms.setUrl(url);
                rdbms.setUsername("sa");
                rdbms.setPassword("");
              });

  @Test
  void shouldLeaveTheSchemaAloneWhenEveryBrokerIsRefused() throws Exception {
    // given
    Awaitility.await("the schema is created")
        .untilAsserted(() -> assertThat(deployedResourceTableExists()).isTrue());
    broker.stop();
    dropAllObjects();
    new LocalViewFile(broker.getWorkingDirectory().resolve(DataCfg.DEFAULT_DIRECTORY))
        .write(viewThatThisBinaryDoesNotSupport());

    // when
    broker.start().await(TestHealthProbe.STARTED);

    // then
    Awaitility.await("the schema stays absent")
        .during(PAST_THE_DISCOVERY_GRACE)
        .atMost(PAST_THE_DISCOVERY_GRACE.multipliedBy(2))
        .untilAsserted(() -> assertThat(deployedResourceTableExists()).isFalse());
  }

  private static ClusterBehavior viewThatThisBinaryDoesNotSupport() {
    final var supported = ClusterBehavior.supportedByThisBinary();
    return ClusterBehavior.ofOrdinals(
        supported.behaviorVersion(), supported.lastSupportedCapability() + 1);
  }

  private void dropAllObjects() throws SQLException {
    try (final var connection = DriverManager.getConnection(url, "sa", "");
        final var statement = connection.createStatement()) {
      statement.execute("DROP ALL OBJECTS");
    }
  }

  private boolean deployedResourceTableExists() throws SQLException {
    try (final var connection = DriverManager.getConnection(url, "sa", "");
        final var tables =
            connection
                .getMetaData()
                .getTables(null, "PUBLIC", "DEPLOYED_RESOURCE", new String[] {"TABLE"})) {
      return tables.next();
    }
  }
}
