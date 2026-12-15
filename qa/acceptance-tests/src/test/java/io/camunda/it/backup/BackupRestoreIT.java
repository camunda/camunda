/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.backup;

import io.camunda.search.connect.configuration.DatabaseType;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration;
import io.camunda.zeebe.test.testcontainers.AzuriteContainer;
import io.camunda.zeebe.test.util.testcontainers.ContainerLogsDumper;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * End-to-end backup and restore test covering Zeebe, Operate, and Tasklist data in a single
 * backup/restore cycle with continuous primary-storage backups disabled. Runs against all supported
 * search backends (Elasticsearch and OpenSearch).
 *
 * <p>This test is on purpose no {@link io.camunda.qa.util.multidb.MultiDbTest}, as we have special
 * requirements on ES and OS, and need direct access.
 *
 * <ul>
 *   <li>We need to configure ES/OS to allow local repositories.
 *   <li>We need to create snapshot repositories with specific ES/OS clients.
 *   <li>We need to create snapshots of the Zeebe exporter indices.
 * </ul>
 *
 * Furthermore, this test will not apply to RDBMS. Continuous primary-storage backup coverage runs
 * in {@link ContinuousBackupRestoreIT}.
 */
@Testcontainers
@ZeebeIntegration
public class BackupRestoreIT extends AbstractAllComponentsBackupRestoreIT {

  @Container private static final AzuriteContainer AZURITE_CONTAINER = new AzuriteContainer();
  @AutoClose private static final Executor EXECUTOR = Executors.newSingleThreadExecutor();

  @RegisterExtension
  @SuppressWarnings("unused")
  final ContainerLogsDumper logsWatcher =
      new ContainerLogsDumper(() -> Map.of("azurite", AZURITE_CONTAINER));

  @ParameterizedTest
  @MethodSource("supportedDatabases")
  void shouldBackupAndRestoreAllData(final DatabaseType databaseType) throws Exception {
    runBackupRestoreForDatabase(databaseType, false, AZURITE_CONTAINER, EXECUTOR);
  }
}
