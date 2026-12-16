/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.backup;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.configuration.WorkingDirectoryConfiguration.WorkingDirectory;
import io.camunda.it.backup.data.DataGenerator;
import io.camunda.it.backup.data.OperateDataGenerator;
import io.camunda.it.backup.data.TasklistDataGenerator;
import io.camunda.search.connect.configuration.DatabaseType;
import io.camunda.zeebe.qa.util.cluster.TestStandaloneApplication;
import io.camunda.zeebe.qa.util.junit.ZeebeIntegration.TestZeebe;
import io.camunda.zeebe.test.testcontainers.AzuriteContainer;
import io.camunda.zeebe.util.VersionUtil;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executor;
import org.agrona.CloseHelper;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;

/**
 * Shared test body for end-to-end backup and restore tests covering Zeebe, Operate, and Tasklist
 * data against Elasticsearch and OpenSearch. Concrete subclasses run standard and continuous backup
 * modes in separate test classes so Maven Failsafe can parallelize them across forks within the
 * 20-minute fork timeout.
 */
abstract class AbstractAllComponentsBackupRestoreIT extends AbstractBackupRestoreIT {

  private static final String REPOSITORY_NAME = "test-repository";
  private static final String INDEX_PREFIX = "backup-restore";
  private static final String PROCESS_ID = "backup-process";
  private static final long BACKUP_ID = 1L;
  private static final Duration CLIENT_TIMEOUT = Duration.ofSeconds(60);
  private static final Duration GENERATOR_TIMEOUT = Duration.ofSeconds(500);

  @TestZeebe(autoStart = false)
  protected TestStandaloneApplication<?> testStandaloneApplication;

  @BeforeAll
  public static void beforeAll() {
    // Non-snapshot version
    VersionUtil.overridePrerelease();
  }

  @AfterAll
  public static void afterAll() {
    VersionUtil.resetVersionForTesting();
  }

  protected final void runBackupRestoreForDatabase(
      final DatabaseType databaseType,
      final boolean continuousBackups,
      final AzuriteContainer azuriteContainer,
      final Executor executor)
      throws Exception {
    testStandaloneApplication =
        super.setup(
            databaseType,
            REPOSITORY_NAME,
            INDEX_PREFIX,
            CLIENT_TIMEOUT,
            azuriteContainer,
            executor,
            continuousBackups);

    final var operateGenerator = new OperateDataGenerator(camundaClient);
    final var tasklistGenerator = new TasklistDataGenerator(camundaClient);
    final var dataGenerator = new DataGenerator(camundaClient, PROCESS_ID, GENERATOR_TIMEOUT);

    try {
      testStandaloneApplication.awaitCompleteTopology();

      // given: create initial data for all components
      operateGenerator.createData();
      operateGenerator.assertData();
      tasklistGenerator.createData();
      tasklistGenerator.assertData();
      dataGenerator.createData();
      dataGenerator.assertData();

      // backup
      exportingActuator.softPause();
      final List<String> snapshots =
          takeHistoryBackup(BACKUP_ID, "All components backup completed");
      takeZeebeBackup(BACKUP_ID, REPOSITORY_NAME);
      exportingActuator.resume();

      // when: mutate state after the backup to prove restore reverts it
      operateGenerator.changeData();
      operateGenerator.assertDataAfterChange();
      tasklistGenerator.changeData();
      tasklistGenerator.assertDataAfterChange();

      testStandaloneApplication.stop();
      webappsDBClient.deleteAllIndices(INDEX_PREFIX);
      webappsDBClient.deleteAllIndexTemplates(INDEX_PREFIX);

      Awaitility.await("indices and templates deleted")
          .untilAsserted(
              () -> {
                assertThat(webappsDBClient.cat(INDEX_PREFIX)).isEmpty();
                assertThat(webappsDBClient.getIndexTemplates(INDEX_PREFIX)).isEmpty();
              });

      webappsDBClient.restore(REPOSITORY_NAME, snapshots);
      restoreZeebe(BACKUP_ID, azuriteContainer, continuousBackups);

      testStandaloneApplication.withBean(
          "workingDirectory", workingDirectory, WorkingDirectory.class);
      testStandaloneApplication.start();
      refreshCamundaClient(
          CLIENT_TIMEOUT,
          client -> {
            operateGenerator.setCamundaClient(client);
            tasklistGenerator.setCamundaClient(client);
            dataGenerator.setCamundaClient(client);
          });

      // then: all components are restored to their pre-backup state
      operateGenerator.assertData();
      tasklistGenerator.assertData();
      dataGenerator.assertData();
      assertThat(webappsDBClient.getIndexTemplates(INDEX_PREFIX)).isNotEmpty();

    } finally {
      CloseHelper.quietCloseAll(
          webappsDBClient,
          camundaClient,
          operateGenerator,
          tasklistGenerator,
          dataGenerator,
          searchContainer,
          testStandaloneApplication);
    }
  }
}
