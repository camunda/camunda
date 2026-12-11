/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db;

import static io.camunda.it.rdbms.db.fixtures.ProcessInstanceFixtures.createAndSaveRandomProcessInstance;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.application.commons.rdbms.RdbmsDataSources;
import io.camunda.db.rdbms.LiquibaseSchemaManager;
import io.camunda.db.rdbms.PerTenantSchemaConfig;
import io.camunda.db.rdbms.RdbmsSchemaVersionStore;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import javax.sql.DataSource;
import liquibase.integration.spring.SpringLiquibase;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

/**
 * After a rollback, the previous minor starts on a schema that the next minor has already upgraded
 * with additions, and keeps writing to and reading from it.
 */
@Tag("rdbms")
@Execution(ExecutionMode.SAME_THREAD)
final class RdbmsSchemaUpgradedByNewerMinorIT {

  @RegisterExtension
  static final CamundaRdbmsInvocationContextProviderExtension TEST_APPLICATIONS =
      CamundaRdbmsInvocationContextProviderExtension.isolated();

  private static final String NEWER_MINOR_CHANGE_LOG =
      "db/changelog/rdbms-exporter-newer-version/changelog-master.xml";

  @TestTemplate
  void shouldStartWriteAndReadOnSchemaUpgradedByNewerMinor(
      final CamundaRdbmsTestApplication testApplication) throws Exception {
    // given: the schema the running version created, upgraded by the next minor with additions
    final var config =
        new PerTenantSchemaConfig(
            testApplication.bean(DataSource.class),
            testApplication.bean(RdbmsDataSources.class).vendorPropertiesFor("default"),
            "",
            true,
            null);
    final var current = SemanticVersion.parse(VersionUtil.getVersion()).orElseThrow();
    final var nextMinor = current.major() + "." + (current.minor() + 1) + ".0";
    new NewerMinorSchemaManager(config, nextMinor).initialize();

    // when: the running version starts on it
    new LiquibaseSchemaManager(config, VersionUtil.getVersion()).initialize();

    // then: it writes to and reads from the schema, and leaves the recorded version
    final var rdbmsService = testApplication.getRdbmsService();
    final var processInstance =
        createAndSaveRandomProcessInstance(rdbmsService.createWriter(1), b -> b);
    assertThat(
            rdbmsService.getProcessInstanceReader().findOne(processInstance.processInstanceKey()))
        .isPresent();
    assertThat(
            new RdbmsSchemaVersionStore(config.dataSource(), "", VersionUtil.getVersion())
                .getCurrentSchemaVersion()
                .schemaVersion())
        .contains(nextMinor);
  }

  private static final class NewerMinorSchemaManager extends LiquibaseSchemaManager {

    private NewerMinorSchemaManager(final PerTenantSchemaConfig config, final String version) {
      super(config, version);
    }

    @Override
    protected SpringLiquibase buildRunner() {
      final var runner = super.buildRunner();
      runner.setChangeLog(NEWER_MINOR_CHANGE_LOG);
      return runner;
    }
  }
}
