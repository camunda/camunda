/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.db.historycleanup;

import static io.camunda.security.core.authz.ResourceAccessChecks.disabled;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.HistoryConfig;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.it.rdbms.db.fixtures.CaseFixtures;
import io.camunda.it.rdbms.db.fixtures.ProcessInstanceFixtures;
import io.camunda.it.rdbms.db.history.ProcessInstanceHistory;
import io.camunda.it.rdbms.db.util.CamundaRdbmsInvocationContextProviderExtension;
import io.camunda.it.rdbms.db.util.CamundaRdbmsTestApplication;
import io.camunda.search.entities.CaseEntity.CaseStageState;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.ExtendWith;

@Tag("rdbms")
@ExtendWith(CamundaRdbmsInvocationContextProviderExtension.class)
public class HistoryCleanupIT extends ProcessInstanceHistory {

  @TestTemplate
  public void shouldExecuteHistoryCleanupSuccessfully(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder().build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long rootProcessInstanceKey = ProcessInstanceFixtures.nextKey();
    createRandomProcessWithRelevantRelatedData(
        testApplication,
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(rootProcessInstanceKey)
                .rootProcessInstanceKey(rootProcessInstanceKey)
                .historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));

    final long otherRootProcessInstanceKey = ProcessInstanceFixtures.nextKey();
    createRandomProcessWithRelevantRelatedData(
        testApplication,
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(otherRootProcessInstanceKey)
                .rootProcessInstanceKey(otherRootProcessInstanceKey));

    processInstanceAndRelatedRecordsExist(testApplication, rootProcessInstanceKey);
    processInstanceAndRelatedRecordsExist(testApplication, otherRootProcessInstanceKey);

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    processInstanceAndRelatedRecordsHaveBeenDeleted(testApplication, rootProcessInstanceKey);
    processInstanceAndRelatedRecordsExist(testApplication, otherRootProcessInstanceKey);
  }

  @TestTemplate
  public void shouldDeleteRootProcessInstanceAfterDrainingChildrenOverBatchSize(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder()
                .history(HistoryConfig.builder().historyCleanupBatchSize(10).build())
                .build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long rootProcessInstanceKey = ProcessInstanceFixtures.nextKey();
    createRandomProcessWithRelevantRelatedData(
        testApplication,
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(rootProcessInstanceKey)
                .rootProcessInstanceKey(rootProcessInstanceKey)
                .historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));

    processInstanceAndRelatedRecordsExist(testApplication, rootProcessInstanceKey);

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    processInstanceAndRelatedRecordsHaveBeenDeleted(testApplication, rootProcessInstanceKey);
  }

  @TestTemplate
  public void shouldDeleteDependentProcesses(final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder().build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long rootProcessInstanceKey = ProcessInstanceFixtures.nextKey();
    createRandomProcessWithRelevantRelatedData(
        testApplication,
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(rootProcessInstanceKey)
                .rootProcessInstanceKey(rootProcessInstanceKey)
                .historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));

    final long dependentProcessInstanceKey =
        createRandomProcessWithRelevantRelatedData(
            testApplication,
            writers,
            b -> b.partitionId(0).rootProcessInstanceKey(rootProcessInstanceKey));

    processInstanceAndRelatedRecordsExist(testApplication, rootProcessInstanceKey);
    processInstanceAndRelatedRecordsExist(testApplication, dependentProcessInstanceKey);

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    processInstanceAndRelatedRecordsHaveBeenDeleted(testApplication, rootProcessInstanceKey);
    processInstanceAndRelatedRecordsHaveBeenDeleted(testApplication, dependentProcessInstanceKey);
  }

  @TestTemplate
  public void shouldDeleteRootProcessInstanceAfterDrainingDependentProcessesOverBatchSize(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder()
                .history(HistoryConfig.builder().historyCleanupBatchSize(10).build())
                .build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long rootProcessInstanceKey = ProcessInstanceFixtures.nextKey();

    ProcessInstanceFixtures.createAndSaveRandomProcessInstance(
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(rootProcessInstanceKey)
                .rootProcessInstanceKey(rootProcessInstanceKey)
                .historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));

    final var dependentProcessInstanceIds = new ArrayList<Long>();
    for (int i = 0; i < 10; i++) {
      final var dependentProcessInstance =
          ProcessInstanceFixtures.createAndSaveRandomProcessInstance(
              writers, b -> b.partitionId(0).rootProcessInstanceKey(rootProcessInstanceKey));
      dependentProcessInstanceIds.add(dependentProcessInstance.processInstanceKey());
    }

    assertThat(processInstanceCount(testApplication, rootProcessInstanceKey)).isEqualTo(1L);
    assertThat(processInstanceCount(testApplication, dependentProcessInstanceIds)).isEqualTo(10L);

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    assertThat(processInstanceCount(testApplication, rootProcessInstanceKey)).isEqualTo(0L);
    assertThat(processInstanceCount(testApplication, dependentProcessInstanceIds)).isEqualTo(0L);
  }

  @TestTemplate
  public void shouldDeleteCaseOfExpiredRootProcessInstance(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder().build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long rootProcessInstanceKey = ProcessInstanceFixtures.nextKey();
    ProcessInstanceFixtures.createAndSaveRandomProcessInstance(
        writers,
        b ->
            b.partitionId(0)
                .processInstanceKey(rootProcessInstanceKey)
                .rootProcessInstanceKey(rootProcessInstanceKey)
                .historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));
    final var caseModel =
        CaseFixtures.createAndSaveCase(
            writers,
            b ->
                b.processInstanceKey(rootProcessInstanceKey)
                    .rootProcessInstanceKey(rootProcessInstanceKey),
            CaseFixtures.createStage(0, "A", CaseStageState.ACTIVE, "B"),
            CaseFixtures.createStage(0, "B", CaseStageState.NOT_STARTED));

    assertThat(processInstanceCount(testApplication, rootProcessInstanceKey)).isEqualTo(1L);
    assertThat(rdbmsService.getCaseReader().getByKey(caseModel.caseKey(), disabled())).isNotNull();

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    assertThat(processInstanceCount(testApplication, rootProcessInstanceKey)).isEqualTo(0L);
    assertThat(rdbmsService.getCaseReader().getByKey(caseModel.caseKey(), disabled())).isNull();
  }

  @TestTemplate
  public void shouldIgnoreNonRootProcessInstancesWithCleanupDateSet(
      final CamundaRdbmsTestApplication testApplication) {
    // given
    final var rdbmsService = testApplication.getRdbmsService();
    final var writers = testApplication.getRdbmsService().createWriter(0);
    final var historyCleanupService =
        new HistoryCleanupService(
            RdbmsWriterConfig.builder().build(),
            writers,
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getAuditLogReader());

    final long processInstanceKey =
        createRandomProcessWithRelevantRelatedData(
            testApplication,
            writers,
            b -> b.partitionId(0).historyCleanupDate(OffsetDateTime.now().minusSeconds(1)));

    // when
    historyCleanupService.cleanupHistory(0, OffsetDateTime.now());

    // then
    processInstanceAndRelatedRecordsExist(testApplication, processInstanceKey);
  }
}
