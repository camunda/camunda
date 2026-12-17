/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter;

import static io.camunda.exporter.utils.CamundaExporterSchemaUtils.createSchemas;
import static io.camunda.search.test.utils.SearchDBExtension.CUSTOM_PREFIX;
import static io.camunda.search.test.utils.SearchDBExtension.TEST_INTEGRATION_OPENSEARCH_AWS_URL;
import static io.camunda.zeebe.protocol.record.value.CaseStageState.ACTIVE;
import static io.camunda.zeebe.protocol.record.value.CaseStageState.COMPLETED;
import static io.camunda.zeebe.protocol.record.value.CaseStageState.NOT_STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.exporter.config.ConnectionTypes;
import io.camunda.exporter.config.ExporterConfiguration;
import io.camunda.exporter.utils.CamundaExporterITTemplateExtension;
import io.camunda.search.test.utils.SearchClientAdapter;
import io.camunda.search.test.utils.SearchDBExtension;
import io.camunda.webapps.schema.descriptors.template.CaseTemplate;
import io.camunda.webapps.schema.entities.cases.CaseEntity;
import io.camunda.webapps.schema.entities.cases.CaseJoinRelation;
import io.camunda.webapps.schema.entities.cases.CaseStageEntity;
import io.camunda.webapps.schema.entities.cases.CaseStageState;
import io.camunda.webapps.schema.entities.cases.CaseState;
import io.camunda.zeebe.exporter.test.ExporterTestConfiguration;
import io.camunda.zeebe.exporter.test.ExporterTestContext;
import io.camunda.zeebe.exporter.test.ExporterTestController;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseRecordValue;
import io.camunda.zeebe.protocol.record.value.CaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseStageRecordValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.junit.jupiter.api.TestTemplate;
import org.junit.jupiter.api.extension.RegisterExtension;

/**
 * Integration tests of the case and case stage handlers, which keep one document per case and one
 * child document per stage in the same index. Every record carries the full case or stage, so a
 * later record has to replace what an earlier flush wrote, and a stage record must not touch the
 * other documents.
 */
@TestInstance(Lifecycle.PER_CLASS)
final class CaseExportIT {

  private static final int PARTITION_ID = 1;
  private static final long CASE_KEY = 3001L;
  private static final long PROCESS_INSTANCE_KEY = 2001L;
  private static final long TIMESTAMP = 1_700_000_000_123L;

  @RegisterExtension private static SearchDBExtension searchDB = SearchDBExtension.create();

  @RegisterExtension
  private static CamundaExporterITTemplateExtension templateExtension =
      new CamundaExporterITTemplateExtension(searchDB);

  private final ProtocolFactory factory = new ProtocolFactory();
  private CamundaExporter exporter;
  private ExporterTestController controller;

  @AfterEach
  void afterEach() throws IOException {
    if (exporter != null) {
      exporter.close();
    }
    final var openSearchAwsInstanceUrl =
        Optional.ofNullable(System.getProperty(TEST_INTEGRATION_OPENSEARCH_AWS_URL)).orElse("");
    if (openSearchAwsInstanceUrl.isEmpty()) {
      searchDB.esClient().indices().delete(req -> req.index(CUSTOM_PREFIX + "*"));
    }
    searchDB.osClient().indices().delete(req -> req.index(CUSTOM_PREFIX + "*"));
  }

  @TestTemplate
  void shouldWriteTheCaseAndItsStagesAsJoinedDocuments(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given
    createSchemas(config);
    exporter = createAndOpenExporter(config);

    // when
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "intake", NOT_STARTED, 101L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "review", NOT_STARTED, 102L));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // then
    final var document =
        clientAdapter.get(String.valueOf(CASE_KEY), caseIndex(config), CaseEntity.class);
    assertThat(document).isNotNull();
    assertThat(document.getCaseKey()).isEqualTo(CASE_KEY);
    assertThat(document.getProcessInstanceKey()).isEqualTo(PROCESS_INSTANCE_KEY);
    assertThat(document.getRootProcessInstanceKey()).isEqualTo(PROCESS_INSTANCE_KEY);
    assertThat(document.getProcessDefinitionId()).isEqualTo("caseExportProcess");
    assertThat(document.getPartitionId()).isEqualTo(PARTITION_ID);
    assertThat(document.getBusinessId()).isEqualTo("claim-42");
    assertThat(document.getTitle()).isEqualTo("Claim of Jane");
    assertThat(document.getState()).isEqualTo(CaseState.ACTIVE);
    assertThat(document.getJoin()).isEqualTo(new CaseJoinRelation("case"));

    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class))
        .as("one case document and one document per stage")
        .hasSize(3);
    final var intake = getStage(clientAdapter, config, "intake");
    assertThat(intake.getCaseKey()).isEqualTo(CASE_KEY);
    assertThat(intake.getRootProcessInstanceKey()).isEqualTo(PROCESS_INSTANCE_KEY);
    assertThat(intake.getState()).isEqualTo(CaseStageState.NOT_STARTED);
    assertThat(intake.getJoin()).isEqualTo(new CaseJoinRelation("stage", CASE_KEY));
    assertThat(getStage(clientAdapter, config, "review").getElementId()).isEqualTo("review");
  }

  @TestTemplate
  void shouldUpdateOnlyTheStageOfAStageRecordInALaterFlush(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given a case with two stages that were created and flushed
    createSchemas(config);
    exporter = createAndOpenExporter(config);
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "intake", NOT_STARTED, 101L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "review", NOT_STARTED, 102L));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // when one stage is activated, in a later flush
    exporter.export(stageRecord(CaseStageIntent.ACTIVATED, "intake", ACTIVE, 103L));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // then the stage changed, the other stage did not, and no document was added
    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class)).hasSize(3);
    assertThat(getStage(clientAdapter, config, "intake").getState())
        .isEqualTo(CaseStageState.ACTIVE);
    assertThat(getStage(clientAdapter, config, "review").getState())
        .isEqualTo(CaseStageState.NOT_STARTED);
  }

  @TestTemplate
  void shouldKeepTheStagesWhenTheCaseIsSuspended(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given
    createSchemas(config);
    exporter = createAndOpenExporter(config);
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.ACTIVATED, "intake", ACTIVE, 101L));
    controller.runScheduledTasks(Duration.ofSeconds(1));

    // when
    exporter.export(caseRecord(CaseIntent.SUSPENDED, CaseLifecycleState.SUSPENDED, 102L));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // then
    final var document =
        clientAdapter.get(String.valueOf(CASE_KEY), caseIndex(config), CaseEntity.class);
    assertThat(document.getState()).isEqualTo(CaseState.SUSPENDED);
    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class)).hasSize(2);
    final var intake = getStage(clientAdapter, config, "intake");
    assertThat(intake.getState()).isEqualTo(CaseStageState.ACTIVE);
    assertThat(intake.getName()).isEqualTo("Stage intake");
  }

  @TestTemplate
  void shouldOverwriteTheCaseAndStageWhenMigrated(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given
    createSchemas(config);
    exporter = createAndOpenExporter(config);
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "intake", NOT_STARTED, 101L));
    controller.runScheduledTasks(Duration.ofSeconds(1));

    // when
    exporter.export(
        caseRecord(CaseIntent.MIGRATED, CaseLifecycleState.ACTIVE, 102L, "caseExportProcessV2"));
    exporter.export(
        stageRecord(
            CaseStageIntent.MIGRATED,
            "intake",
            "Migrated intake",
            COMPLETED,
            103L,
            "caseExportProcessV2"));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // then
    final var document =
        clientAdapter.get(String.valueOf(CASE_KEY), caseIndex(config), CaseEntity.class);
    assertThat(document.getProcessDefinitionId()).isEqualTo("caseExportProcessV2");
    final var intake = getStage(clientAdapter, config, "intake");
    assertThat(intake.getName()).isEqualTo("Migrated intake");
    assertThat(intake.getState()).isEqualTo(CaseStageState.COMPLETED);
    assertThat(intake.getProcessDefinitionId()).isEqualTo("caseExportProcessV2");
    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class))
        .as("the migration overwrites the documents instead of adding new ones")
        .hasSize(2);
  }

  @TestTemplate
  void shouldDeleteTheStageDocumentWhenTheStageIsDeleted(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given
    createSchemas(config);
    exporter = createAndOpenExporter(config);
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "intake", NOT_STARTED, 101L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "review", NOT_STARTED, 102L));
    controller.runScheduledTasks(Duration.ofSeconds(1));

    // when
    exporter.export(stageRecord(CaseStageIntent.DELETED, "review", NOT_STARTED, 103L));
    controller.runScheduledTasks(Duration.ofSeconds(1));
    clientAdapter.refresh();

    // then
    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class))
        .as("the case and the stage that was not deleted")
        .hasSize(2);
    assertThat(getStage(clientAdapter, config, "review")).isNull();
    assertThat(getStage(clientAdapter, config, "intake")).isNotNull();
  }

  @TestTemplate
  void shouldDeleteAStageThatWasCreatedInTheSameBatch(
      final ExporterConfiguration config, final SearchClientAdapter clientAdapter)
      throws IOException {
    // given a batch size that keeps all three records in one bulk request until the scheduled flush
    config.getBulk().setSize(10);
    createSchemas(config);
    exporter = createAndOpenExporter(config);

    // when
    exporter.export(caseRecord(CaseIntent.CREATED, CaseLifecycleState.ACTIVE, 100L));
    exporter.export(stageRecord(CaseStageIntent.CREATED, "review", NOT_STARTED, 101L));
    exporter.export(stageRecord(CaseStageIntent.DELETED, "review", NOT_STARTED, 102L));
    // the exporter flushes the pending bulk when it closes
    exporter.close();
    clientAdapter.refresh();

    // then
    assertThat(clientAdapter.searchAll(caseIndexPattern(config), Map.class))
        .as("only the case document remains")
        .hasSize(1);
    assertThat(getStage(clientAdapter, config, "review")).isNull();
  }

  private static CaseStageEntity getStage(
      final SearchClientAdapter clientAdapter,
      final ExporterConfiguration config,
      final String elementId)
      throws IOException {
    // a child document is only found with the routing it was written with
    return clientAdapter.get(
        CASE_KEY + "-" + elementId,
        String.valueOf(CASE_KEY),
        caseIndex(config),
        CaseStageEntity.class);
  }

  private Record<CaseRecordValue> caseRecord(
      final CaseIntent intent, final CaseLifecycleState state, final long position) {
    return caseRecord(intent, state, position, "caseExportProcess");
  }

  private Record<CaseRecordValue> caseRecord(
      final CaseIntent intent,
      final CaseLifecycleState state,
      final long position,
      final String bpmnProcessId) {
    return factory.generateRecord(
        ValueType.CASE,
        r ->
            r.withIntent(intent)
                .withBrokerVersion("8.11.0")
                .withPartitionId(PARTITION_ID)
                .withPosition(position)
                .withKey(CASE_KEY)
                // the random timestamp of the factory is outside the range of a date field
                .withTimestamp(TIMESTAMP)
                .withValue(
                    ImmutableCaseRecordValue.builder()
                        .from(factory.generateObject(CaseRecordValue.class))
                        .withCaseKey(CASE_KEY)
                        .withState(state)
                        .withProcessInstanceKey(PROCESS_INSTANCE_KEY)
                        .withBpmnProcessId(bpmnProcessId)
                        .withBusinessId("claim-42")
                        .withTitle("Claim of Jane")
                        .withStorageOrdinal(0)
                        .build()));
  }

  private Record<CaseStageRecordValue> stageRecord(
      final CaseStageIntent intent,
      final String elementId,
      final io.camunda.zeebe.protocol.record.value.CaseStageState state,
      final long position) {
    return stageRecord(
        intent, elementId, "Stage " + elementId, state, position, "caseExportProcess");
  }

  private Record<CaseStageRecordValue> stageRecord(
      final CaseStageIntent intent,
      final String elementId,
      final String name,
      final io.camunda.zeebe.protocol.record.value.CaseStageState state,
      final long position,
      final String bpmnProcessId) {
    return factory.generateRecord(
        ValueType.CASE_STAGE,
        r ->
            r.withIntent(intent)
                .withBrokerVersion("8.11.0")
                .withPartitionId(PARTITION_ID)
                .withPosition(position)
                .withKey(CASE_KEY)
                .withTimestamp(TIMESTAMP)
                .withValue(
                    ImmutableCaseStageRecordValue.builder()
                        .from(factory.generateObject(CaseStageRecordValue.class))
                        .withCaseKey(CASE_KEY)
                        .withElementId(elementId)
                        .withName(name)
                        .withState(state)
                        .withStart(false)
                        .withAlternative(false)
                        .withNextStageIds(List.of())
                        .withProcessInstanceKey(PROCESS_INSTANCE_KEY)
                        .withBpmnProcessId(bpmnProcessId)
                        .withStorageOrdinal(0)
                        .build()));
  }

  private CamundaExporter createAndOpenExporter(final ExporterConfiguration config) {
    final var camundaExporter = new CamundaExporter();
    final var context =
        new ExporterTestContext()
            .setConfiguration(new ExporterTestConfiguration<>("camundaExporter", config));
    camundaExporter.configure(context);
    controller = new ExporterTestController();
    camundaExporter.open(controller);
    return camundaExporter;
  }

  private static CaseTemplate caseTemplate(final ExporterConfiguration config) {
    final var isElasticsearch = ConnectionTypes.isElasticSearch(config.getConnect().getType());
    return new CaseTemplate(config.getConnect().getIndexPrefix(), isElasticsearch);
  }

  private static String caseIndex(final ExporterConfiguration config) {
    return caseTemplate(config).getFullQualifiedName();
  }

  private static String caseIndexPattern(final ExporterConfiguration config) {
    return caseTemplate(config).getIndexPattern();
  }
}
