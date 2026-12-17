/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.rdbms.exporter;

import static io.camunda.cluster.PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID;
import static io.camunda.it.rdbms.db.fixtures.CommonFixtures.nextKey;
import static io.camunda.it.rdbms.exporter.RecordFixtures.NO_PARENT_EXISTS_KEY;
import static java.time.ZoneOffset.UTC;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.db.rdbms.RdbmsSchemaManagerRegistry;
import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.RdbmsServiceFactory;
import io.camunda.db.rdbms.exception.ExporterPositionMismatchException;
import io.camunda.db.rdbms.sql.ExporterPositionMapper;
import io.camunda.db.rdbms.write.RdbmsMapperBundle;
import io.camunda.db.rdbms.write.RdbmsWriterConfig.HistoryDeletionConfig;
import io.camunda.db.rdbms.write.domain.ExporterPositionModel;
import io.camunda.db.rdbms.write.service.HistoryCleanupService;
import io.camunda.db.rdbms.write.service.HistoryDeletionService;
import io.camunda.exporter.rdbms.RdbmsExportHandler;
import io.camunda.exporter.rdbms.RdbmsExporter;
import io.camunda.exporter.rdbms.RdbmsExporterWrapper;
import io.camunda.exporter.rdbms.handlers.FormExportHandler;
import io.camunda.exporter.rdbms.replication.ReplicationControllerFactory;
import io.camunda.search.entities.AuditLogEntity.AuditLogEntityType;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationCategory;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationResult;
import io.camunda.search.entities.AuditLogEntity.AuditLogOperationType;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationItemEntity;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationItemState;
import io.camunda.search.entities.BatchOperationEntity.BatchOperationState;
import io.camunda.search.entities.BatchOperationType;
import io.camunda.search.entities.CaseEntity;
import io.camunda.search.entities.DecisionInstanceEntity.DecisionDefinitionType;
import io.camunda.search.entities.FlowNodeInstanceEntity;
import io.camunda.search.entities.FlowNodeInstanceEntity.FlowNodeState;
import io.camunda.search.entities.IncidentEntity.IncidentState;
import io.camunda.search.entities.MessageSubscriptionEntity.MessageSubscriptionState;
import io.camunda.search.entities.ProcessDefinitionEntity;
import io.camunda.search.entities.ProcessInstanceEntity;
import io.camunda.search.entities.ProcessInstanceEntity.ProcessInstanceState;
import io.camunda.search.entities.SequenceFlowEntity;
import io.camunda.search.entities.UserEntity;
import io.camunda.search.filter.UserFilter.Builder;
import io.camunda.search.query.AuditLogQuery;
import io.camunda.search.query.BatchOperationItemQuery;
import io.camunda.search.query.GlobalJobStatisticsQuery;
import io.camunda.search.query.SearchQueryResult;
import io.camunda.search.query.SequenceFlowQuery;
import io.camunda.search.query.UserQuery;
import io.camunda.security.api.model.authz.AuthorizationOwnerType;
import io.camunda.security.api.model.authz.AuthorizationResourceType;
import io.camunda.security.api.model.authz.PermissionType;
import io.camunda.security.core.authz.AuthorizationCheck;
import io.camunda.security.core.authz.ResourceAccessChecks;
import io.camunda.security.core.authz.TenantCheck;
import io.camunda.zeebe.auth.Authorization;
import io.camunda.zeebe.broker.exporter.context.ExporterConfiguration;
import io.camunda.zeebe.broker.exporter.context.ExporterContext;
import io.camunda.zeebe.exporter.api.ExporterException;
import io.camunda.zeebe.exporter.test.ExporterTestController;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AuthorizationIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationChunkIntent;
import io.camunda.zeebe.protocol.record.intent.BatchOperationIntent;
import io.camunda.zeebe.protocol.record.intent.CaseIntent;
import io.camunda.zeebe.protocol.record.intent.CaseStageIntent;
import io.camunda.zeebe.protocol.record.intent.ClusterVariableIntent;
import io.camunda.zeebe.protocol.record.intent.GroupIntent;
import io.camunda.zeebe.protocol.record.intent.HistoryDeletionIntent;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.JobMetricsBatchIntent;
import io.camunda.zeebe.protocol.record.intent.MappingRuleIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessMessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.RoleIntent;
import io.camunda.zeebe.protocol.record.intent.TenantIntent;
import io.camunda.zeebe.protocol.record.intent.UserIntent;
import io.camunda.zeebe.protocol.record.intent.UserTaskIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.mapper.AuthzModelMapper;
import io.camunda.zeebe.protocol.record.value.AuthorizationRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationChunkRecordValue;
import io.camunda.zeebe.protocol.record.value.BatchOperationCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ClusterVariableRecordValue;
import io.camunda.zeebe.protocol.record.value.DecisionEvaluationRecordValue;
import io.camunda.zeebe.protocol.record.value.GroupRecordValue;
import io.camunda.zeebe.protocol.record.value.HistoryDeletionType;
import io.camunda.zeebe.protocol.record.value.ImmutableBatchOperationChunkRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableBatchOperationCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableBatchOperationItemValue;
import io.camunda.zeebe.protocol.record.value.ImmutableEvaluatedDecisionValue;
import io.camunda.zeebe.protocol.record.value.ImmutableGroupRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableJobMetricsValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableStatusMetricsValue;
import io.camunda.zeebe.protocol.record.value.ImmutableUserTaskRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableVariableSourceValue;
import io.camunda.zeebe.protocol.record.value.JobMetricsBatchRecordValue.StatusMetricsValue;
import io.camunda.zeebe.protocol.record.value.JobMetricsExportState;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.MappingRuleRecordValue;
import io.camunda.zeebe.protocol.record.value.MessageStartEventSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessMessageSubscriptionRecordValue;
import io.camunda.zeebe.protocol.record.value.RoleRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.protocol.record.value.TenantRecordValue;
import io.camunda.zeebe.protocol.record.value.UserRecordValue;
import io.camunda.zeebe.protocol.record.value.UserTaskRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableSourceValue;
import io.camunda.zeebe.protocol.record.value.deployment.DecisionRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.DecisionRequirementsRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.Form;
import io.camunda.zeebe.protocol.record.value.deployment.ImmutableProcess;
import io.camunda.zeebe.protocol.record.value.deployment.Process;
import io.camunda.zeebe.test.util.Strings;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.time.Duration;
import java.time.InstantSource;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;

@Tag("rdbms")
@SpringBootTest(classes = {RdbmsTestConfiguration.class})
@TestPropertySource(
    properties = {
      "spring.liquibase.enabled=false",
      "camunda.data.secondary-storage.type=rdbms",
      "camunda.data.secondary-storage.rdbms.queue-size=0",
    })
class RdbmsExporterIT {

  private static final RecordFixtures FIXTURES = new RecordFixtures();
  private static final Map<String, Object> USER = Map.of(Authorization.AUTHORIZED_USERNAME, "demo");
  private final ExporterTestController controller = new ExporterTestController();
  @Autowired private RdbmsSchemaManagerRegistry rdbmsSchemaManagerRegistry;
  @Autowired private DataSource dataSource;
  @Autowired private RdbmsServiceFactory rdbmsServiceFactory;
  @Autowired private Map<String, RdbmsMapperBundle> rdbmsMapperBundles;
  private RdbmsService rdbmsService;
  private ExporterPositionMapper exporterPositionMapper;
  private RdbmsExporterWrapper exporter;

  @BeforeEach
  void setUp() {
    rdbmsService =
        rdbmsServiceFactory.createRdbmsService(
            DEFAULT_PHYSICAL_TENANT_ID, new SimpleMeterRegistry());
    exporterPositionMapper =
        rdbmsMapperBundles.get(DEFAULT_PHYSICAL_TENANT_ID).exporterPositionMapper();
    final var exporterConfiguration = new ExporterConfiguration("foo", Map.of("queueSize", 0));
    exporter =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            rdbmsSchemaManagerRegistry,
            Map.of(
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                exporterConfiguration.instantiate(
                    io.camunda.exporter.rdbms.ExporterConfiguration.class)));
    exporter.configure(
        new ExporterContext(
            null,
            exporterConfiguration,
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1),
            "",
            null,
            Mockito.mock(MeterRegistry.class, Mockito.RETURNS_DEEP_STUBS),
            InstantSource.system()));
    exporter.open(controller);
  }

  /**
   * Verify, that the exporter position is correct. Makes the search for false tests easier.
   *
   * <p>Use always FIXTURES.nextPosition() when creating a record, otherwise other tests will fail!
   */
  @AfterEach
  void tearDown() {
    final var lastExporterPosition = exporterPositionMapper.findOne(1);
    if (lastExporterPosition != null) {
      assertThat(lastExporterPosition.lastExportedPosition()).isEqualTo(FIXTURES.currentPosition());
    }
  }

  @Test
  public void shouldExportProcessInstance() {
    // given
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();

    // when
    exporter.export(processInstanceRecord);

    // then
    final var key =
        ((ProcessInstanceRecordValue) processInstanceRecord.getValue()).getProcessInstanceKey();
    final var processInstance = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(processInstance).isNotEmpty();
    verifyRootProcessInstanceKey(processInstance.get(), processInstanceRecord);

    // given
    final var processInstanceCompletedRecord = FIXTURES.getProcessInstanceCompletedRecord(key);

    // when
    exporter.export(processInstanceCompletedRecord);

    // then
    final var completedProcessInstance = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(completedProcessInstance).isNotEmpty();
    assertThat(completedProcessInstance.get().state()).isEqualTo(ProcessInstanceState.COMPLETED);
    verifyRootProcessInstanceKey(completedProcessInstance.get(), processInstanceRecord);
  }

  @Test
  public void shouldExportRootProcessInstance() {
    // given
    final var rootProcessInstanceRecord =
        FIXTURES.getProcessInstanceStartedRecord(NO_PARENT_EXISTS_KEY);

    // when
    exporter.export(rootProcessInstanceRecord);

    // then
    final var key =
        ((ProcessInstanceRecordValue) rootProcessInstanceRecord.getValue()).getProcessInstanceKey();
    final var processInstance = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(processInstance).isNotEmpty();
    verifyRootProcessInstanceKey(processInstance.get(), rootProcessInstanceRecord);

    // given
    final var rootProcessInstanceCompletedRecord =
        FIXTURES.getProcessInstanceCompletedRecord(key, NO_PARENT_EXISTS_KEY);

    // when
    exporter.export(rootProcessInstanceCompletedRecord);

    // then
    final var rootCompletedProcessInstance = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(rootCompletedProcessInstance).isNotEmpty();
    assertThat(rootCompletedProcessInstance.get().state())
        .isEqualTo(ProcessInstanceState.COMPLETED);
    assertThat(rootCompletedProcessInstance.get().parentProcessInstanceKey()).isNull();
    assertThat(rootCompletedProcessInstance.get().parentFlowNodeInstanceKey()).isNull();
    verifyRootProcessInstanceKey(rootCompletedProcessInstance.get(), rootProcessInstanceRecord);
  }

  @Test
  public void shouldUpdateBusinessIdOnLateAssignment() {
    // given - a running process instance is exported
    final var startedRecord = FIXTURES.getProcessInstanceStartedRecord();
    exporter.export(startedRecord);
    final var key = ((ProcessInstanceRecordValue) startedRecord.getValue()).getProcessInstanceKey();
    final var before = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(before).isNotEmpty();

    // when - a business id is assigned late to that running instance
    final var assignedRecord =
        FIXTURES.getProcessInstanceBusinessIdAssignedRecord(key, "late-business-id");
    exporter.export(assignedRecord);

    // then - only the business id of the existing row changed, nothing else
    final var after = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(after).isNotEmpty();
    assertThat(after.get().businessId()).isEqualTo("late-business-id");
    assertThat(after.get().state()).isEqualTo(before.get().state());
    assertThat(after.get().processDefinitionId()).isEqualTo(before.get().processDefinitionId());
    assertThat(after.get().processDefinitionKey()).isEqualTo(before.get().processDefinitionKey());
    assertThat(after.get().startDate()).isEqualTo(before.get().startDate());
  }

  @Test
  public void shouldExportProcessDefinition() {
    // given
    final var processDefinitionRecord = FIXTURES.getProcessDefinitionCreatedRecord();

    // when
    exporter.export(processDefinitionRecord);

    // then
    final var key = ((Process) processDefinitionRecord.getValue()).getProcessDefinitionKey();
    final var processDefinition = rdbmsService.getProcessDefinitionReader().findOne(key);
    assertThat(processDefinition).isNotEmpty();
    assertThat(processDefinition).map(ProcessDefinitionEntity::bpmnXml).isPresent();
    assertThat(processDefinition).map(ProcessDefinitionEntity::formId).contains("test");
  }

  @Test
  public void shouldExportVariables() {
    // given
    final Record<RecordValue> variableCreatedRecord =
        ImmutableRecord.builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.VARIABLE))
            .withIntent(VariableIntent.CREATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build();

    // when
    exporter.export(variableCreatedRecord);

    // then
    final var variable = rdbmsService.getVariableReader().findOne(variableCreatedRecord.getKey());
    final VariableRecordValue variableRecordValue =
        (VariableRecordValue) variableCreatedRecord.getValue();
    assertThat(variable).isNotNull();
    assertThat(variable.value()).isEqualTo(variableRecordValue.getValue());
    assertThat(variable.processInstanceKey())
        .isEqualTo(variableRecordValue.getProcessInstanceKey());
    assertThat(variable.rootProcessInstanceKey())
        .isEqualTo(variableRecordValue.getRootProcessInstanceKey());
  }

  @Test
  public void shouldExportEveryChangeOfAVariableToTheHistory() throws SQLException {
    // given two changes of one variable by a user
    final var variableKey = System.nanoTime();
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.API)
            .withElementInstanceKey(77L)
            .withElementId("task-1")
            .build();
    final var created =
        variableRecord(VariableIntent.CREATED, variableKey, "\"first\"", source, USER);
    final var updated =
        variableRecord(VariableIntent.UPDATED, variableKey, "\"second\"", source, USER);

    // when
    exporter.export(created);
    exporter.export(updated);

    // then both changes are separate rows, ordered by their key
    final var rows = historyRowsOf(variableKey);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).itemKey()).isLessThan(rows.get(1).itemKey());
    assertThat(rows).extracting(HistoryRow::operationType).containsExactly("CREATE", "UPDATE");
    assertThat(rows).extracting(HistoryRow::value).containsExactly("\"first\"", "\"second\"");
    assertThat(rows).extracting(HistoryRow::variableOperationType).containsOnly("API");
    assertThat(rows).extracting(HistoryRow::actorType).containsOnly("USER");
    assertThat(rows).extracting(HistoryRow::actorId).containsOnly("demo");
    assertThat(rows).extracting(HistoryRow::elementInstanceKey).containsOnly(77L);
    assertThat(rows).extracting(HistoryRow::elementId).containsOnly("task-1");
  }

  @Test
  public void shouldExportAnEventFromBeforeTheUpgradeToTheHistoryWithoutCausingElement()
      throws SQLException {
    // given the protocol reports a missing causing element as -1 and an empty string
    final var variableKey = System.nanoTime();
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.API)
            .withElementInstanceKey(-1L)
            .withElementId("")
            .build();

    // when
    exporter.export(variableRecord(VariableIntent.CREATED, variableKey, "\"value\"", source, USER));

    // then
    final var rows = historyRowsOf(variableKey);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).elementInstanceKey()).isNull();
    assertThat(rows.get(0).elementId()).isNull();
  }

  @Test
  public void shouldExportTheLocalValuesOfAUserTaskCompletionUnderTheMappedName()
      throws SQLException {
    // given
    final var variableKey = System.nanoTime();
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.USER_TASK_COMPLETION_LOCAL)
            .build();

    // when
    exporter.export(variableRecord(VariableIntent.CREATED, variableKey, "\"value\"", source, USER));

    // then the history has no type for the local values, so it stores the regular type
    final var rows = historyRowsOf(variableKey);
    assertThat(rows).hasSize(1);
    assertThat(rows.get(0).variableOperationType()).isEqualTo("USER_TASK_COMPLETION");
    assertThat(rows.get(0).actorType()).isEqualTo("USER");
    assertThat(rows.get(0).actorId()).isEqualTo("demo");
  }

  @Test
  public void shouldNotExportAChangeOfTheEngineToTheHistoryWithTheDefaultConfiguration()
      throws SQLException {
    // given
    final var variableKey = System.nanoTime();
    final var source =
        ImmutableVariableSourceValue.builder()
            .withType(VariableOperationType.INPUT_MAPPING)
            .build();

    // when
    exporter.export(variableRecord(VariableIntent.CREATED, variableKey, "\"value\"", source, USER));

    // then the current value is still exported
    assertThat(historyRowsOf(variableKey)).isEmpty();
    assertThat(rdbmsService.getVariableReader().findOne(variableKey)).isNotNull();
  }

  @Test
  public void shouldExportGlobalClusterVariables() {
    // given
    final Record<RecordValue> clusterVariableCreatedRecord =
        FIXTURES.getGlobalClusterVariableRecord(ClusterVariableIntent.CREATED);

    // when
    exporter.export(clusterVariableCreatedRecord);

    final ClusterVariableRecordValue clusterVariableRecordValue =
        (ClusterVariableRecordValue) clusterVariableCreatedRecord.getValue();

    // then
    final var variable =
        rdbmsService
            .getClusterVariableReader()
            .getGloballyScopedClusterVariable(
                clusterVariableRecordValue.getName(),
                ResourceAccessChecks.of(AuthorizationCheck.disabled(), TenantCheck.disabled()));

    assertThat(variable).isNotNull();
    assertThat(variable.value()).isEqualTo(clusterVariableRecordValue.getValue());
    assertThat(variable.name()).isEqualTo(clusterVariableRecordValue.getName());
    assertThat(variable.scope().toString())
        .isEqualTo(clusterVariableRecordValue.getScope().toString());
  }

  @Test
  public void shouldExportTenantClusterVariables() {
    // given
    final Record<RecordValue> clusterVariableCreatedRecord =
        FIXTURES.getTenantClusterVariableRecord("tenant-1", ClusterVariableIntent.CREATED);

    // when
    exporter.export(clusterVariableCreatedRecord);

    final ClusterVariableRecordValue clusterVariableRecordValue =
        (ClusterVariableRecordValue) clusterVariableCreatedRecord.getValue();

    // then
    final var variable =
        rdbmsService
            .getClusterVariableReader()
            .getTenantScopedClusterVariable(
                clusterVariableRecordValue.getName(),
                clusterVariableRecordValue.getTenantId(),
                ResourceAccessChecks.of(AuthorizationCheck.disabled(), TenantCheck.disabled()));

    assertThat(variable).isNotNull();
    assertThat(variable.value()).isEqualTo(clusterVariableRecordValue.getValue());
    assertThat(variable.tenantId()).isEqualTo(clusterVariableRecordValue.getTenantId());
    assertThat(variable.name()).isEqualTo(clusterVariableRecordValue.getName());
    assertThat(variable.scope().toString())
        .isEqualTo(clusterVariableRecordValue.getScope().toString());
  }

  @Test
  public void shouldExportAll() {
    // given
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
    final var variableCreated = FIXTURES.getVariableCreatedRecord();
    final List<Record<RecordValue>> recordList = List.of(processInstanceRecord, variableCreated);

    // when
    recordList.forEach(record -> exporter.export(record));

    // then
    final var key =
        ((ProcessInstanceRecordValue) processInstanceRecord.getValue()).getProcessInstanceKey();
    final var processInstance = rdbmsService.getProcessInstanceReader().findOne(key);
    assertThat(processInstance).isNotEmpty();
    verifyRootProcessInstanceKey(processInstance.get(), processInstanceRecord);

    final var variable = rdbmsService.getVariableReader().findOne(variableCreated.getKey());
    final VariableRecordValue variableRecordValue =
        (VariableRecordValue) variableCreated.getValue();
    assertThat(variable).isNotNull();
    assertThat(variable.value()).isEqualTo(variableRecordValue.getValue());
  }

  @Test
  public void shouldExportElement() {
    // given
    final var elementRecord = FIXTURES.getElementActivatingRecord();

    // when
    exporter.export(elementRecord);

    // then
    final var key = elementRecord.getKey();
    final var element = rdbmsService.getFlowNodeInstanceReader().findOne(key);
    assertThat(element).isNotEmpty();
    verifyRootProcessInstanceKey(element.get(), elementRecord);

    // given
    final var elementCompleteRecord = FIXTURES.getElementCompletedRecord(key);

    // when
    exporter.export(elementCompleteRecord);

    // then
    final var completedElement = rdbmsService.getFlowNodeInstanceReader().findOne(key);
    assertThat(completedElement).isNotEmpty();
    assertThat(completedElement.get().state()).isEqualTo(FlowNodeState.COMPLETED);
    // Default tree path
    assertThat(completedElement.get().treePath()).isEqualTo("1/2");
    verifyRootProcessInstanceKey(completedElement.get(), elementRecord);
  }

  @Test
  public void shouldExportSequenceFlow() {
    // given
    final var flowTakenRecord = FIXTURES.getSequenceFlowTakenRecord();

    // when
    exporter.export(flowTakenRecord);

    // then
    final var key = flowTakenRecord.getKey();
    final var sequenceFlowQuery =
        SequenceFlowQuery.of(b -> b.filter(f -> f.processInstanceKey(key)));
    final var sequenceFlows = rdbmsService.getSequenceFlowReader().search(sequenceFlowQuery);
    assertThat(sequenceFlows.total()).isEqualTo(1L);
    final var sequenceFlow = sequenceFlows.items().getFirst();
    verifyRootProcessInstanceKey(sequenceFlow, flowTakenRecord);

    // given
    final var flowDeletedRecord =
        FIXTURES.getSequenceFlowDeletedRecord(key, flowTakenRecord.getValue());

    // when
    exporter.export(flowDeletedRecord);

    // then
    final var deletedSequenceFlows = rdbmsService.getSequenceFlowReader().search(sequenceFlowQuery);
    assertThat(deletedSequenceFlows.total()).isEqualTo(0L);
    assertThat(deletedSequenceFlows.items()).isEmpty();
  }

  @Test
  public void shouldExportUserTask() {
    // given
    final var userTaskRecord = FIXTURES.getUserTaskCreatingRecord();

    // when
    exporter.export(userTaskRecord);

    // then
    final UserTaskRecordValue recordValue = (UserTaskRecordValue) userTaskRecord.getValue();
    final var key = recordValue.getUserTaskKey();
    final var userTask = rdbmsService.getUserTaskReader().findOne(key);
    assertThat(userTask).isNotEmpty();
    assertThat(userTask.get().processInstanceKey()).isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(userTask.get().rootProcessInstanceKey())
        .isEqualTo(recordValue.getRootProcessInstanceKey());
  }

  @Test
  public void shouldExportCaseWithStages() {
    // given - a case with two stages, A leads to B, and the case gets its business id late
    final long caseKey = nextKey();
    final long processInstanceKey = nextKey();
    final List<Record<RecordValue>> records =
        List.of(
            FIXTURES.getCaseRecord(
                CaseIntent.CREATED, caseKey, processInstanceKey, "", CaseLifecycleState.ACTIVE),
            FIXTURES.getCaseStageRecord(
                CaseStageIntent.CREATED,
                caseKey,
                processInstanceKey,
                "A",
                CaseStageState.NOT_STARTED,
                List.of("B")),
            FIXTURES.getCaseStageRecord(
                CaseStageIntent.CREATED,
                caseKey,
                processInstanceKey,
                "B",
                CaseStageState.NOT_STARTED,
                List.of()),
            FIXTURES.getCaseStageRecord(
                CaseStageIntent.ACTIVATED,
                caseKey,
                processInstanceKey,
                "A",
                CaseStageState.ACTIVE,
                List.of("B")),
            FIXTURES.getCaseRecord(
                CaseIntent.BUSINESS_ID_ASSIGNED,
                caseKey,
                processInstanceKey,
                "case-business-id",
                CaseLifecycleState.ACTIVE));

    // when
    records.forEach(exporter::export);

    // then
    final var caseReader = rdbmsService.getCaseReader();
    final var entity = caseReader.getByKey(caseKey, ResourceAccessChecks.disabled());
    assertThat(entity).isNotNull();
    assertThat(entity.businessId()).isEqualTo("case-business-id");
    assertThat(entity.state()).isEqualTo(CaseEntity.CaseState.ACTIVE);
    assertThat(entity.stages())
        .extracting(CaseEntity.CaseStageEntity::elementId, CaseEntity.CaseStageEntity::state)
        .containsExactly(
            tuple("A", CaseEntity.CaseStageState.ACTIVE),
            tuple("B", CaseEntity.CaseStageState.NOT_STARTED));
    assertThat(entity.stages().getFirst().nextStageIds()).containsExactly("B");
    assertThat(entity.stages().getLast().nextStageIds()).isEmpty();

    // when - the root process instance is deleted
    final var writers = rdbmsService.createWriter(1L);
    final var deleted =
        writers
            .getCaseWriter()
            .deleteRootProcessInstanceRelatedData(List.of(processInstanceKey), 100);
    writers.flush();

    // then - the case was stored with the process instance key as root key
    assertThat(deleted).isEqualTo(1);
    assertThat(caseReader.getByKey(caseKey, ResourceAccessChecks.disabled())).isNull();
  }

  @Test
  public void shouldExportDecisionRequirements() {
    // given
    final var record = FIXTURES.getDecisionRequirementsCreatedRecord();

    // when
    exporter.export(record);

    // then
    final var key =
        ((DecisionRequirementsRecordValue) record.getValue()).getDecisionRequirementsKey();
    final var entity = rdbmsService.getDecisionRequirementsReader().findOne(key);
    assertThat(entity).isNotEmpty();
  }

  @Test
  public void shouldExportDecisionDefinition() {
    // given
    final var decisionDefinitionRecord = FIXTURES.getDecisionDefinitionCreatedRecord();

    // when
    exporter.export(decisionDefinitionRecord);

    // then
    final var key = ((DecisionRecordValue) decisionDefinitionRecord.getValue()).getDecisionKey();
    final var definition = rdbmsService.getDecisionDefinitionReader().findOne(key);
    assertThat(definition).isNotEmpty();
  }

  @Test
  public void shouldExportDecisionEvaluation() {
    // given
    final ImmutableEvaluatedDecisionValue evaluatedDecisionValue =
        ImmutableEvaluatedDecisionValue.builder()
            .withDecisionEvaluationInstanceKey("1234")
            .withDecisionId("decision-id")
            .withDecisionKey(123L)
            .withDecisionType(DecisionDefinitionType.DECISION_TABLE.toString())
            .build();
    final var decisionEvaluationRecord =
        FIXTURES.getDecisionEvaluationEvaluatedRecord(List.of(evaluatedDecisionValue));

    // when
    exporter.export(decisionEvaluationRecord);

    // then
    final var key = evaluatedDecisionValue.getDecisionEvaluationInstanceKey();
    final var decisionInstance = rdbmsService.getDecisionInstanceReader().findOne(key);
    assertThat(decisionInstance).isNotEmpty();
    final var recordValue = (DecisionEvaluationRecordValue) decisionEvaluationRecord.getValue();
    assertThat(decisionInstance.get().processInstanceKey())
        .isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(decisionInstance.get().rootProcessInstanceKey())
        .isEqualTo(recordValue.getRootProcessInstanceKey());
  }

  @Test
  public void shouldExportUpdateAndDeleteUser() {
    // given
    final var userRecord = FIXTURES.getUserRecord(42L, "test", UserIntent.CREATED);
    final var userRecordValue = ((UserRecordValue) userRecord.getValue());

    // when
    exporter.export(userRecord);

    // then
    final var user = rdbmsService.getUserReader().findOneByUsername(userRecordValue.getUsername());
    assertThat(user).isNotEmpty();
    assertThat(user.get().userKey()).isEqualTo(userRecordValue.getUserKey());
    assertThat(user.get().username()).isEqualTo(userRecordValue.getUsername());
    assertThat(user.get().name()).isEqualTo(userRecordValue.getName());
    assertThat(user.get().email()).isEqualTo(userRecordValue.getEmail());
    assertThat(user.get().password()).isEqualTo(userRecordValue.getPassword());

    // given
    final var updateUserRecord = FIXTURES.getUserRecord(42L, "test", UserIntent.UPDATED);
    final var updateUserRecordValue = ((UserRecordValue) updateUserRecord.getValue());

    // when
    exporter.export(updateUserRecord);

    // then
    final var updatedUser =
        rdbmsService.getUserReader().findOneByUsername(updateUserRecordValue.getUsername());
    assertThat(updatedUser).isNotEmpty();
    assertThat(updatedUser.get().userKey()).isEqualTo(updateUserRecordValue.getUserKey());
    assertThat(updatedUser.get().username()).isEqualTo(updateUserRecordValue.getUsername());
    assertThat(updatedUser.get().name()).isEqualTo(updateUserRecordValue.getName());
    assertThat(updatedUser.get().email()).isEqualTo(updateUserRecordValue.getEmail());
    assertThat(updatedUser.get().password()).isEqualTo(updateUserRecordValue.getPassword());

    // when
    exporter.export(FIXTURES.getUserRecord(42L, "test", UserIntent.DELETED));

    // then
    final var deletedUser =
        rdbmsService.getUserReader().findOneByUsername(userRecordValue.getUsername());
    assertThat(deletedUser).isEmpty();
  }

  @Test
  public void shouldExportAndUpdateTenant() {
    final var tenantId = "tenant=" + nextKey();
    // given
    final var tenantRecord = FIXTURES.getTenantRecord(42L, tenantId, TenantIntent.CREATED);
    final var tenantRecordValue = ((TenantRecordValue) tenantRecord.getValue());

    // when
    exporter.export(tenantRecord);

    // then
    final var tenant =
        rdbmsService
            .getTenantReader()
            .findOne(((TenantRecordValue) tenantRecord.getValue()).getTenantId());
    assertThat(tenant).isNotEmpty();
    assertThat(tenant.get().key()).isEqualTo(tenantRecord.getKey());
    assertThat(tenant.get().key()).isEqualTo(tenantRecordValue.getTenantKey());
    assertThat(tenant.get().tenantId()).isEqualTo(tenantRecordValue.getTenantId());
    assertThat(tenant.get().name()).isEqualTo(tenantRecordValue.getName());

    // given
    final var updateTenantRecord = FIXTURES.getTenantRecord(42L, tenantId, TenantIntent.UPDATED);
    final var updateTenantRecordValue = ((TenantRecordValue) updateTenantRecord.getValue());

    // when
    exporter.export(updateTenantRecord);

    // then
    final var updatedTenant =
        rdbmsService
            .getTenantReader()
            .findOne(((TenantRecordValue) tenantRecord.getValue()).getTenantId());
    assertThat(updatedTenant).isNotEmpty();
    assertThat(updatedTenant.get().key()).isEqualTo(updateTenantRecordValue.getTenantKey());
    assertThat(updatedTenant.get().tenantId()).isEqualTo(updateTenantRecordValue.getTenantId());
    assertThat(updatedTenant.get().name()).isEqualTo(updateTenantRecordValue.getName());
  }

  @Test
  public void shouldExportUpdateAndDeleteRole() {
    // given
    final var roleId = "roleId";
    final var roleRecord = FIXTURES.getRoleRecord(roleId, RoleIntent.CREATED);
    final var recordValue = (RoleRecordValue) roleRecord.getValue();

    // when
    exporter.export(roleRecord);

    // then
    final var role = rdbmsService.getRoleReader().findOne(recordValue.getRoleId());
    assertThat(role).isNotEmpty();
    assertThat(role.get().roleKey()).isEqualTo(recordValue.getRoleKey());
    assertThat(role.get().roleId()).isEqualTo(recordValue.getRoleId());
    assertThat(role.get().name()).isEqualTo(recordValue.getName());
    assertThat(role.get().description()).isEqualTo(recordValue.getDescription());

    // given
    final var updateRoleRecord = FIXTURES.getRoleRecord(roleId, RoleIntent.UPDATED);
    final var updateRoleRecordValue = ((RoleRecordValue) updateRoleRecord.getValue());

    // when
    exporter.export(updateRoleRecord);

    // then
    final var updatedRole = rdbmsService.getRoleReader().findOne(recordValue.getRoleId());
    assertThat(updatedRole).isNotEmpty();
    assertThat(updatedRole.get().roleKey()).isEqualTo(updateRoleRecordValue.getRoleKey());
    assertThat(updatedRole.get().roleId()).isEqualTo(updateRoleRecordValue.getRoleId());
    assertThat(updatedRole.get().name()).isEqualTo(updateRoleRecordValue.getName());
    assertThat(updatedRole.get().description()).isEqualTo(updateRoleRecordValue.getDescription());

    // when
    exporter.export(FIXTURES.getRoleRecord(roleId, RoleIntent.DELETED));

    // then
    final var deletedRole = rdbmsService.getRoleReader().findOne(recordValue.getRoleId());
    assertThat(deletedRole).isEmpty();
  }

  @Test
  public void shouldExportRoleAndAddAndDeleteMember() {
    // given
    final var username = "username";
    final var userRecord = FIXTURES.getUserRecord(1L, username, UserIntent.CREATED);
    final var roleId = "roleId";
    final var roleRecord = FIXTURES.getRoleRecord(roleId, RoleIntent.CREATED);
    final var recordValue = (RoleRecordValue) roleRecord.getValue();
    exporter.export(userRecord);

    // when
    exporter.export(roleRecord);

    // then
    final var role = rdbmsService.getRoleReader().findOne(recordValue.getRoleId());
    assertThat(role).isNotEmpty();
    assertThat(role.get().roleKey()).isEqualTo(recordValue.getRoleKey());
    assertThat(role.get().roleId()).isEqualTo(recordValue.getRoleId());
    assertThat(role.get().name()).isEqualTo(recordValue.getName());
    assertThat(role.get().description()).isEqualTo(recordValue.getDescription());

    // when
    exporter.export(FIXTURES.getRoleRecord(roleId, RoleIntent.ENTITY_ADDED, username));

    // then
    assertThat(rdbmsService.getRoleReader().findOne(recordValue.getRoleId())).isPresent();
    final var usersWithRole =
        rdbmsService
            .getUserReader()
            .search(
                UserQuery.of(q -> q.filter(new Builder().roleId(recordValue.getRoleId()).build())))
            .items();
    assertThat(usersWithRole).extracting(UserEntity::username).containsExactly(username);

    // when
    exporter.export(FIXTURES.getRoleRecord(roleId, RoleIntent.ENTITY_REMOVED, username));

    // then
    assertThat(rdbmsService.getRoleReader().findOne(recordValue.getRoleId())).isPresent();
    final var usersWithRoleAfterDeletion =
        rdbmsService
            .getUserReader()
            .search(
                UserQuery.of(q -> q.filter(new Builder().roleId(recordValue.getRoleId()).build())))
            .items();
    assertThat(usersWithRoleAfterDeletion).isEmpty();
  }

  @Test
  public void shouldExportUpdateAndDeleteGroup() {
    // given
    final var groupId = Strings.newRandomValidIdentityId();
    final var groupRecord = FIXTURES.getGroupRecord(groupId, GroupIntent.CREATED);
    final var groupRecordValue = ((GroupRecordValue) groupRecord.getValue());

    // when
    exporter.export(groupRecord);

    // then
    final var group =
        rdbmsService
            .getGroupReader()
            .findOne(((GroupRecordValue) groupRecord.getValue()).getGroupId());
    assertThat(group).isNotEmpty();
    assertThat(group.get().groupKey()).isEqualTo(groupRecordValue.getGroupKey());
    assertThat(group.get().groupId()).isEqualTo(groupRecordValue.getGroupId());
    assertThat(group.get().name()).isEqualTo(groupRecordValue.getName());
    assertThat(group.get().description()).isEqualTo(groupRecordValue.getDescription());

    // given
    final var updateGroupRecord = FIXTURES.getGroupRecord(groupId, GroupIntent.UPDATED);
    final var updateGroupRecordValue = ((GroupRecordValue) updateGroupRecord.getValue());

    // when
    exporter.export(updateGroupRecord);

    // then
    final var updatedGroup =
        rdbmsService
            .getGroupReader()
            .findOne(((GroupRecordValue) groupRecord.getValue()).getGroupId());
    assertThat(updatedGroup).isNotEmpty();
    assertThat(updatedGroup.get().groupKey()).isEqualTo(updateGroupRecordValue.getGroupKey());
    assertThat(updatedGroup.get().groupId()).isEqualTo(updateGroupRecordValue.getGroupId());
    assertThat(updatedGroup.get().name()).isEqualTo(updateGroupRecordValue.getName());
    assertThat(updatedGroup.get().description()).isEqualTo(updateGroupRecordValue.getDescription());

    // when
    exporter.export(FIXTURES.getGroupRecord(groupId, GroupIntent.DELETED));

    // then
    final var deletedGroup =
        rdbmsService
            .getGroupReader()
            .findOne(((GroupRecordValue) groupRecord.getValue()).getGroupId());
    assertThat(deletedGroup).isEmpty();
  }

  @Test
  public void shouldExportIncident() {
    // given
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
    final var processInstanceKey =
        ((ProcessInstanceRecordValue) processInstanceRecord.getValue()).getProcessInstanceKey();
    final var rootProcessInstanceKey =
        getProcessInstanceRootProcessInstanceKey(processInstanceRecord);
    exporter.export(processInstanceRecord);
    final var elementRecord = FIXTURES.getElementActivatingRecord(processInstanceKey);
    final var elementInstanceKey = elementRecord.getKey();
    exporter.export(elementRecord);

    // when
    final var incidentKey = 42L;
    final var incidentRecord =
        FIXTURES.getIncidentRecord(
            IncidentIntent.CREATED,
            incidentKey,
            processInstanceKey,
            rootProcessInstanceKey,
            elementInstanceKey);
    exporter.export(incidentRecord);

    // then
    final var element = rdbmsService.getFlowNodeInstanceReader().findOne(elementInstanceKey);
    assertThat(element).isNotEmpty();
    assertThat(element.get().incidentKey()).isEqualTo(incidentKey);
    assertThat(element.get().hasIncident()).isTrue();

    final var processInstance = rdbmsService.getProcessInstanceReader().findOne(processInstanceKey);
    assertThat(processInstance).isNotEmpty();
    assertThat(processInstance.get().hasIncident()).isTrue();

    final var incident = rdbmsService.getIncidentReader().findOne(incidentKey);
    assertThat(incident).isNotEmpty();
    assertThat(incident.get().incidentKey()).isEqualTo(incidentKey);
    assertThat(incident.get().state()).isEqualTo(IncidentState.ACTIVE);
    assertThat(incident.get().processInstanceKey()).isEqualTo(processInstanceKey);
    assertThat(incident.get().rootProcessInstanceKey()).isEqualTo(rootProcessInstanceKey);

    // given
    final var incidentResolvedRecord =
        FIXTURES.getIncidentRecord(
            IncidentIntent.RESOLVED,
            incidentKey,
            processInstanceKey,
            rootProcessInstanceKey,
            elementInstanceKey);

    // when
    exporter.export(incidentResolvedRecord);

    // then
    final var element2 = rdbmsService.getFlowNodeInstanceReader().findOne(elementInstanceKey);
    assertThat(element2).isNotEmpty();
    assertThat(element2.get().incidentKey()).isNull();
    assertThat(element2.get().hasIncident()).isFalse();

    final var processInstance2 =
        rdbmsService.getProcessInstanceReader().findOne(processInstanceKey);
    assertThat(processInstance2).isNotEmpty();
    assertThat(processInstance2.get().hasIncident()).isFalse();

    final var incident2 = rdbmsService.getIncidentReader().findOne(incidentKey).orElseThrow();
    assertThat(incident2.state()).isEqualTo(IncidentState.RESOLVED);
    assertThat(incident2.processInstanceKey()).isEqualTo(processInstanceKey);
    assertThat(incident2.rootProcessInstanceKey()).isEqualTo(rootProcessInstanceKey);
  }

  @Test
  public void shouldKeepStartDateAndIncidentOfProcessInstanceOnMigration() {
    // given - a running process instance with an open incident
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
    final var processInstanceKey =
        ((ProcessInstanceRecordValue) processInstanceRecord.getValue()).getProcessInstanceKey();
    exporter.export(processInstanceRecord);
    final var elementRecord = FIXTURES.getElementActivatingRecord(processInstanceKey);
    exporter.export(elementRecord);
    exporter.export(
        FIXTURES.getIncidentRecord(
            IncidentIntent.CREATED,
            nextKey(),
            processInstanceKey,
            getProcessInstanceRootProcessInstanceKey(processInstanceRecord),
            elementRecord.getKey()));
    final var before =
        rdbmsService.getProcessInstanceReader().findOne(processInstanceKey).orElseThrow();
    assertThat(before.hasIncident()).isTrue();

    // when - the instance is migrated to another process definition
    final long targetProcessDefinitionKey = nextKey();
    exporter.export(
        FIXTURES.getElementMigratedRecord(
            processInstanceRecord, targetProcessDefinitionKey, "target-process", "target-process"));

    // then - the definition changed, but the start date and the open incident are kept
    final var after =
        rdbmsService.getProcessInstanceReader().findOne(processInstanceKey).orElseThrow();
    assertThat(after.processDefinitionKey()).isEqualTo(targetProcessDefinitionKey);
    assertThat(after.processDefinitionId()).isEqualTo("target-process");
    assertThat(after.processDefinitionVersion()).isEqualTo(before.processDefinitionVersion() + 1);
    assertThat(after.hasIncident()).isTrue();
    assertThat(after.startDate()).isEqualTo(before.startDate());
  }

  @Test
  public void shouldKeepStartDateOfElementOnMigration() {
    // given - an active element
    final var elementRecord = FIXTURES.getElementActivatingRecord();
    exporter.export(elementRecord);
    final var before =
        rdbmsService.getFlowNodeInstanceReader().findOne(elementRecord.getKey()).orElseThrow();

    // when - the element is migrated to another process definition
    final long targetProcessDefinitionKey = nextKey();
    exporter.export(
        FIXTURES.getElementMigratedRecord(
            elementRecord, targetProcessDefinitionKey, "target-process", "targetTask"));

    // then - the element points to the target definition, but keeps its start date
    final var after =
        rdbmsService.getFlowNodeInstanceReader().findOne(elementRecord.getKey()).orElseThrow();
    assertThat(after.flowNodeId()).isEqualTo("targetTask");
    assertThat(after.processDefinitionKey()).isEqualTo(targetProcessDefinitionKey);
    assertThat(after.processDefinitionId()).isEqualTo("target-process");
    assertThat(after.state()).isEqualTo(FlowNodeState.ACTIVE);
    assertThat(after.startDate()).isEqualTo(before.startDate());
  }

  @Test
  public void shouldKeepCreationTimeOfIncidentOnMigration() {
    // given - an open incident on an element of a running process instance
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
    final var processInstanceKey =
        ((ProcessInstanceRecordValue) processInstanceRecord.getValue()).getProcessInstanceKey();
    exporter.export(processInstanceRecord);
    final var elementRecord = FIXTURES.getElementActivatingRecord(processInstanceKey);
    exporter.export(elementRecord);
    final long incidentKey = nextKey();
    final var incidentRecord =
        FIXTURES.getIncidentRecord(
            IncidentIntent.CREATED,
            incidentKey,
            processInstanceKey,
            getProcessInstanceRootProcessInstanceKey(processInstanceRecord),
            elementRecord.getKey());
    exporter.export(incidentRecord);
    final var before = rdbmsService.getIncidentReader().findOne(incidentKey).orElseThrow();

    // when - the incident is migrated along with its process instance
    final long targetProcessDefinitionKey = nextKey();
    exporter.export(
        FIXTURES.getIncidentMigratedRecord(
            incidentRecord, targetProcessDefinitionKey, "target-process", "targetTask"));

    // then - the incident points to the target definition, but keeps its creation time
    final var after = rdbmsService.getIncidentReader().findOne(incidentKey).orElseThrow();
    assertThat(after.processDefinitionKey()).isEqualTo(targetProcessDefinitionKey);
    assertThat(after.processDefinitionId()).isEqualTo("target-process");
    assertThat(after.flowNodeId()).isEqualTo("targetTask");
    assertThat(after.state()).isEqualTo(IncidentState.ACTIVE);
    assertThat(after.creationTime()).isEqualTo(before.creationTime());
  }

  @Test
  public void shouldExportJobBatchMetrics() {
    // given
    final var startTime = OffsetDateTime.now(UTC).truncatedTo(ChronoUnit.MILLIS);
    final var lastCreatedAt = startTime.plusSeconds(1);
    final var lastFailedAt = startTime.plusSeconds(2);
    final var lastCompletedAt = startTime.plusSeconds(3);
    final var endTime = startTime.plusSeconds(4);
    final var encodedStrings =
        List.of("tenant1", "worker1", "jobType1", "tenant2", "worker2", "jobType2");
    // Create array of StatusMetricsValue sized for all states
    final StatusMetricsValue[] metricsArray = new StatusMetricsValue[3];

    metricsArray[JobMetricsExportState.CREATED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(3)
            .withLastUpdatedAt(lastCreatedAt.toInstant().toEpochMilli())
            .build();
    metricsArray[JobMetricsExportState.FAILED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(5)
            .withLastUpdatedAt(lastFailedAt.toInstant().toEpochMilli())
            .build();
    metricsArray[JobMetricsExportState.COMPLETED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(10)
            .withLastUpdatedAt(lastCompletedAt.toInstant().toEpochMilli())
            .build();

    final var statusMetrics = List.of(metricsArray);

    // Create second set of metrics for the other tenant/worker/jobType
    final StatusMetricsValue[] metricsArray2 = new StatusMetricsValue[3];

    metricsArray2[JobMetricsExportState.CREATED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(7)
            .withLastUpdatedAt(lastCreatedAt.toInstant().toEpochMilli())
            .build();
    metricsArray2[JobMetricsExportState.FAILED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(2)
            .withLastUpdatedAt(lastFailedAt.toInstant().toEpochMilli())
            .build();
    metricsArray2[JobMetricsExportState.COMPLETED.getIndex()] =
        ImmutableStatusMetricsValue.builder()
            .withCount(15)
            .withLastUpdatedAt(lastCompletedAt.toInstant().toEpochMilli())
            .build();

    final var statusMetrics2 = List.of(metricsArray2);

    final var metrics =
        List.of(
            ImmutableJobMetricsValue.builder()
                .withTenantIdIndex(0)
                .withWorkerNameIndex(1)
                .withJobTypeIndex(2)
                .withStatusMetrics(statusMetrics)
                .build(),
            ImmutableJobMetricsValue.builder()
                .withTenantIdIndex(3)
                .withWorkerNameIndex(4)
                .withJobTypeIndex(5)
                .withStatusMetrics(statusMetrics2)
                .build());
    final var jobBatchRecord =
        FIXTURES.getJobMetricsBatchRecord(
            JobMetricsBatchIntent.EXPORTED,
            startTime.toInstant().toEpochMilli(),
            endTime.toInstant().toEpochMilli(),
            encodedStrings,
            metrics,
            false);

    // when
    exporter.export(jobBatchRecord);

    // then
    assertGetGlobalJobStatistics(startTime, endTime, lastCreatedAt, lastFailedAt, lastCompletedAt);
  }

  private void assertGetGlobalJobStatistics(
      final OffsetDateTime startTime,
      final OffsetDateTime endTime,
      final OffsetDateTime lastCreatedAt,
      final OffsetDateTime lastFailedAt,
      final OffsetDateTime lastCompletedAt) {
    final var jobBatchMetrics =
        rdbmsService
            .getJobMetricsBatchDbReader()
            .getGlobalJobStatistics(
                GlobalJobStatisticsQuery.of(
                    b ->
                        b.filter(
                            f -> f.from(startTime.minusSeconds(1)).to(endTime.plusSeconds(1)))),
                ResourceAccessChecks.of(AuthorizationCheck.disabled(), TenantCheck.disabled()));
    assertThat(jobBatchMetrics).isNotNull();
    assertThat(jobBatchMetrics.isIncomplete()).isFalse();
    final var createdJobMetrics = jobBatchMetrics.created();
    assertThat(createdJobMetrics.count()).isEqualTo(10); // 3 + 7
    assertThat(createdJobMetrics.lastUpdatedAt()).isEqualTo(lastCreatedAt);
    final var failedJobMetrics = jobBatchMetrics.failed();
    assertThat(failedJobMetrics.count()).isEqualTo(7); // 5 + 2
    assertThat(failedJobMetrics.lastUpdatedAt()).isEqualTo(lastFailedAt);
    final var completedJobMetrics = jobBatchMetrics.completed();
    assertThat(completedJobMetrics.count()).isEqualTo(25); // 10 + 15
    assertThat(completedJobMetrics.lastUpdatedAt()).isEqualTo(lastCompletedAt);
  }

  @Test
  public void shouldExportForm() {
    // given
    final var formCreatedRecord = FIXTURES.getFormCreatedRecord();

    // when
    exporter.export(formCreatedRecord);

    // then
    final var formKey = ((Form) formCreatedRecord.getValue()).getFormKey();
    final var formEntity = rdbmsService.getFormReader().findOne(formKey);
    assertThat(formEntity).isNotEmpty();
  }

  @Test
  public void shouldExportMessageSubscription() {
    // given
    final var messageSubscriptionRecord =
        ImmutableRecord.<ProcessMessageSubscriptionRecordValue>builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS_MESSAGE_SUBSCRIPTION))
            .withIntent(ProcessMessageSubscriptionIntent.CREATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build();

    // when
    exporter.export(messageSubscriptionRecord);

    // then
    final var messageSubscription =
        rdbmsService.getMessageSubscriptionReader().findOne(messageSubscriptionRecord.getKey());
    assertThat(messageSubscription).isNotEmpty();
    final var recordValue = messageSubscriptionRecord.getValue();
    assertThat(messageSubscription.get().processInstanceKey())
        .isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(messageSubscription.get().rootProcessInstanceKey())
        .isEqualTo(recordValue.getRootProcessInstanceKey());
  }

  @Test
  public void shouldUpdateDeletedMessageSubscription() {
    // given
    final var messageSubscriptionRecord =
        ImmutableRecord.builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS_MESSAGE_SUBSCRIPTION))
            .withIntent(ProcessMessageSubscriptionIntent.CREATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build();

    exporter.export(messageSubscriptionRecord);

    // when
    exporter.export(
        ImmutableRecord.builder()
            .from(messageSubscriptionRecord)
            .withIntent(ProcessMessageSubscriptionIntent.DELETED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build());

    // then
    final var messageSubscription =
        rdbmsService.getMessageSubscriptionReader().findOne(messageSubscriptionRecord.getKey());
    assertThat(messageSubscription).isPresent();
    assertThat(messageSubscription.get().messageSubscriptionState())
        .isEqualTo(MessageSubscriptionState.DELETED);
  }

  @Test
  public void shouldExportCorrelatedMessageSubscription() {
    // given
    final Record<ProcessMessageSubscriptionRecordValue> correlatedMessageSubscriptionRecord =
        ImmutableRecord.<ProcessMessageSubscriptionRecordValue>builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS_MESSAGE_SUBSCRIPTION))
            .withIntent(ProcessMessageSubscriptionIntent.CORRELATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build();

    // when
    exporter.export(correlatedMessageSubscriptionRecord);

    // then
    final var recordValue = correlatedMessageSubscriptionRecord.getValue();
    final var correlatedMessageSubscription =
        rdbmsService
            .getCorrelatedMessageSubscriptionReader()
            .findOne(recordValue.getMessageKey(), correlatedMessageSubscriptionRecord.getKey());
    assertThat(correlatedMessageSubscription).isNotEmpty();
    assertThat(correlatedMessageSubscription.get().processInstanceKey())
        .isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(correlatedMessageSubscription.get().rootProcessInstanceKey())
        .isEqualTo(recordValue.getRootProcessInstanceKey());
    assertThat(correlatedMessageSubscription.get().businessId())
        .isEqualTo(recordValue.getBusinessId());
  }

  @Test
  public void shouldExportCorrelatedMessageSubscriptionFromStartEvent() {
    // given
    final Record<MessageStartEventSubscriptionRecordValue> messageStartEventSubRecord =
        ImmutableRecord.<MessageStartEventSubscriptionRecordValue>builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.MESSAGE_START_EVENT_SUBSCRIPTION))
            .withIntent(MessageStartEventSubscriptionIntent.CORRELATED)
            .withPosition(FIXTURES.nextPosition())
            .withTimestamp(System.currentTimeMillis())
            .build();

    // when
    exporter.export(messageStartEventSubRecord);

    // then
    final var recordValue = messageStartEventSubRecord.getValue();
    final var correlatedMessageSubscription =
        rdbmsService
            .getCorrelatedMessageSubscriptionReader()
            .findOne(recordValue.getMessageKey(), messageStartEventSubRecord.getKey());
    assertThat(correlatedMessageSubscription).isNotEmpty();
    final var processInstanceKey = recordValue.getProcessInstanceKey();
    assertThat(correlatedMessageSubscription.get().processInstanceKey())
        .isEqualTo(processInstanceKey);
    assertThat(correlatedMessageSubscription.get().rootProcessInstanceKey())
        .isEqualTo(processInstanceKey);
    assertThat(correlatedMessageSubscription.get().businessId())
        .isEqualTo(recordValue.getBusinessId());
  }

  @Test
  public void shouldExportCreatedAndDeletedMapping() {
    // given
    final var mappingRuleCreatedRecord = FIXTURES.getMappingRuleRecord(MappingRuleIntent.CREATED);

    // when
    exporter.export(mappingRuleCreatedRecord);

    // then
    final var mappingRuleId =
        ((MappingRuleRecordValue) mappingRuleCreatedRecord.getValue()).getMappingRuleId();
    final var mappingRule = rdbmsService.getMappingRuleReader().findOne(mappingRuleId);
    assertThat(mappingRule).isNotEmpty();

    // given
    final var mappingDeletedRecord =
        mappingRuleCreatedRecord
            .withIntent(MappingRuleIntent.DELETED)
            .withPosition(FIXTURES.nextPosition());

    // when
    exporter.export(mappingDeletedRecord);

    // then
    final var deletedMapping = rdbmsService.getMappingRuleReader().findOne(mappingRuleId);
    assertThat(deletedMapping).isEmpty();
  }

  @Test
  public void shouldExportAndUpdateAuthorization() {
    // given
    final var authorizationRecord =
        FIXTURES.getAuthorizationRecord(
            AuthorizationIntent.CREATED,
            1337L,
            "foo",
            AuthorizationOwnerType.USER,
            AuthorizationResourceType.PROCESS_DEFINITION,
            "resource1",
            Set.of(PermissionType.READ, PermissionType.CREATE));

    // when
    exporter.export(authorizationRecord);

    // then
    final var recordValue = (AuthorizationRecordValue) authorizationRecord.getValue();
    final var authorization =
        rdbmsService
            .getAuthorizationReader()
            .findOne(
                recordValue.getOwnerId(),
                recordValue.getOwnerType().name(),
                recordValue.getResourceType().name())
            .orElse(null);
    assertThat(authorization).isNotNull();

    // given
    final var authorizationUpdatedRecord =
        FIXTURES.getAuthorizationRecord(
            AuthorizationIntent.UPDATED,
            1337L,
            "foo",
            AuthorizationOwnerType.USER,
            AuthorizationResourceType.PROCESS_DEFINITION,
            "resource1",
            Set.of(PermissionType.UPDATE, PermissionType.DELETE));

    // when
    exporter.export(authorizationUpdatedRecord);

    // then
    final var updatedAuthorization =
        rdbmsService
            .getAuthorizationReader()
            .findOne(
                recordValue.getOwnerId(),
                recordValue.getOwnerType().name(),
                recordValue.getResourceType().name())
            .orElse(null);

    assertThat(updatedAuthorization).isNotNull();
    assertThat(updatedAuthorization.permissionTypes()).hasSize(2);
    assertThat(updatedAuthorization.permissionTypes())
        .containsExactlyInAnyOrder(PermissionType.UPDATE, PermissionType.DELETE);
  }

  @Test
  public void shouldExportAndDeleteAuthorization() {
    // given
    final var authorizationRecord =
        FIXTURES.getAuthorizationRecord(
            AuthorizationIntent.CREATED,
            1337L,
            "foo",
            AuthorizationOwnerType.USER,
            AuthorizationResourceType.PROCESS_DEFINITION,
            "resource1",
            Set.of(PermissionType.READ, PermissionType.CREATE));

    // when
    exporter.export(authorizationRecord);

    // then
    final var recordValue = (AuthorizationRecordValue) authorizationRecord.getValue();
    final var authorization =
        rdbmsService
            .getAuthorizationReader()
            .findOne(
                recordValue.getOwnerId(),
                recordValue.getOwnerType().name(),
                recordValue.getResourceType().name())
            .orElse(null);
    assertThat(authorization).isNotNull();

    // given
    final var authorizationDeletedRecord =
        FIXTURES.getAuthorizationRecord(
            AuthorizationIntent.DELETED,
            recordValue.getAuthorizationKey(),
            recordValue.getOwnerId(),
            AuthzModelMapper.fromProtocol(recordValue.getOwnerType()),
            AuthzModelMapper.fromProtocol(recordValue.getResourceType()),
            recordValue.getResourceId(),
            AuthzModelMapper.fromProtocolPermissionTypes(recordValue.getPermissionTypes()));

    // when
    exporter.export(authorizationDeletedRecord);

    // then
    final var deletedAuthorization =
        rdbmsService
            .getAuthorizationReader()
            .findOne(
                recordValue.getOwnerId(),
                recordValue.getOwnerType().name(),
                recordValue.getResourceType().name())
            .orElse(null);
    assertThat(deletedAuthorization).isNull();
  }

  @Test
  public void shouldExportBatchOperationCreatedRecord() {
    // given
    final Record<BatchOperationCreationRecordValue> record =
        RecordFixtures.FACTORY.generateRecord(
            ValueType.BATCH_OPERATION_CREATION,
            r ->
                r.withIntent(BatchOperationIntent.CREATED)
                    .withTimestamp(System.currentTimeMillis()));
    final long batchOperationKey = record.getKey();
    final var batchOperationCreationRecord =
        ImmutableRecord.<BatchOperationCreationRecordValue>builder()
            .from(record)
            .withPosition(FIXTURES.nextPosition())
            .withValue(
                ImmutableBatchOperationCreationRecordValue.builder()
                    .from(record.getValue())
                    .withBatchOperationKey(batchOperationKey)
                    .withBatchOperationType(
                        io.camunda.zeebe.protocol.record.value.BatchOperationType
                            .MIGRATE_PROCESS_INSTANCE)
                    .build())
            .build();

    // when
    exporter.export(batchOperationCreationRecord);

    // then
    final var batchOperation =
        rdbmsService.getBatchOperationReader().findOne(String.valueOf(batchOperationKey));
    assertThat(batchOperation)
        .hasValueSatisfying(
            entity -> {
              assertThat(entity.state()).isEqualTo(BatchOperationState.CREATED);
              assertThat(entity.startDate()).isNull();
              assertThat(entity.operationType())
                  .isEqualTo(BatchOperationType.MIGRATE_PROCESS_INSTANCE);
              assertThat(entity.batchOperationKey()).isEqualTo(String.valueOf(batchOperationKey));
            });
  }

  @Test
  public void shouldExportBatchOperationActivatedRecord() {
    // given
    final var batchOperationKey =
        givenBatchOperationCreatedAndActivated(
            io.camunda.zeebe.protocol.record.value.BatchOperationType.MIGRATE_PROCESS_INSTANCE);

    final var batchOperation =
        rdbmsService.getBatchOperationReader().findOne(String.valueOf(batchOperationKey));
    assertThat(batchOperation)
        .hasValueSatisfying(
            entity -> {
              assertThat(entity.operationType())
                  .isEqualTo(BatchOperationType.MIGRATE_PROCESS_INSTANCE);
              assertThat(entity.state()).isEqualTo(BatchOperationState.ACTIVE);
              assertThat(entity.startDate()).isNotNull();
              assertThat(entity.operationsTotalCount()).isEqualTo(0L);
              assertThat(entity.operationsCompletedCount()).isEqualTo(0L);
              assertThat(entity.operationsFailedCount()).isEqualTo(0L);
            });
  }

  @Test
  public void shouldExportBatchOperationChunkRecord() {
    final var batchOperationKey =
        givenBatchOperationCreatedAndActivated(
            io.camunda.zeebe.protocol.record.value.BatchOperationType.MODIFY_PROCESS_INSTANCE);

    final var itemKey = 9043L;
    final var processInstanceKey = 9044L;
    final var rootProcessInstanceKey = 9033L;

    final Record<BatchOperationChunkRecordValue> record =
        RecordFixtures.FACTORY.generateRecord(ValueType.BATCH_OPERATION_CHUNK);
    final var batchOperationChunkedRecord =
        ImmutableRecord.<BatchOperationChunkRecordValue>builder()
            .from(record)
            .withIntent(BatchOperationChunkIntent.CREATE)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .withBatchOperationReference(batchOperationKey)
            .withValue(
                ImmutableBatchOperationChunkRecordValue.builder()
                    .from(record.getValue())
                    .withBatchOperationKey(batchOperationKey)
                    .withItems(
                        List.of(
                            ImmutableBatchOperationItemValue.builder()
                                .withItemKey(itemKey)
                                .withProcessInstanceKey(processInstanceKey)
                                .withRootProcessInstanceKey(rootProcessInstanceKey)
                                .build()))
                    .build())
            .build();
    // when
    exporter.export(batchOperationChunkedRecord);

    // then
    final var batchOperation =
        rdbmsService.getBatchOperationReader().findOne(String.valueOf(batchOperationKey));
    assertThat(batchOperation).isNotEmpty();
    assertThat(batchOperation.get().operationType())
        .isEqualTo(BatchOperationType.MODIFY_PROCESS_INSTANCE);
    assertThat(batchOperation.get().state()).isEqualTo(BatchOperationState.ACTIVE);
    assertThat(batchOperation.get().operationsTotalCount()).isEqualTo(1L);
    assertThat(batchOperation.get().operationsCompletedCount()).isEqualTo(0L);
    assertThat(batchOperation.get().operationsFailedCount()).isEqualTo(0L);

    final var results = searchBatchOperationItems(itemKey);
    final var items = results.items();
    assertThat(items).hasSize(1);
    final var item = items.getFirst();
    assertThat(item.itemKey()).isEqualTo(itemKey);
    assertThat(item.processInstanceKey()).isEqualTo(processInstanceKey);
    assertThat(item.rootProcessInstanceKey()).isEqualTo(rootProcessInstanceKey);
    assertThat(item.operationType()).isEqualTo(BatchOperationType.MODIFY_PROCESS_INSTANCE);
    assertThat(item.state()).isEqualTo(BatchOperationItemState.ACTIVE);
  }

  @Test
  public void
      shouldUpsertBatchOperationItemForProcessInstanceHistoryDeletionThatRelatesToBatchOperation() {
    // given
    final var batchOperationKey =
        givenBatchOperationCreatedAndActivated(
            io.camunda.zeebe.protocol.record.value.BatchOperationType.DELETE_PROCESS_INSTANCE);

    final var resourceKey = 1153L;
    final var deletionRecord =
        withBatchOperationReference(
            FIXTURES.getRejectedHistoryDeletionRecord(
                HistoryDeletionIntent.DELETE, resourceKey, HistoryDeletionType.PROCESS_INSTANCE),
            batchOperationKey);

    // when
    exporter.export(deletionRecord);

    // then
    final var results = searchBatchOperationItems(resourceKey);
    final var items = results.items();
    assertThat(items).hasSize(1);
    final var item = items.getFirst();
    assertThat(item.itemKey()).isEqualTo(resourceKey);
    assertThat(item.processInstanceKey()).isEqualTo(resourceKey);
    assertThat(item.rootProcessInstanceKey()).isNull();
    assertThat(item.operationType()).isEqualTo(BatchOperationType.DELETE_PROCESS_INSTANCE);
    assertThat(item.state()).isEqualTo(BatchOperationItemState.FAILED);
  }

  @Test
  public void
      shouldUpsertBatchOperationItemForDecisionInstanceHistoryDeletionThatRelatesToBatchOperation() {
    // given
    final var batchOperationKey =
        givenBatchOperationCreatedAndActivated(
            io.camunda.zeebe.protocol.record.value.BatchOperationType.DELETE_DECISION_INSTANCE);

    final var resourceKey = 1154L;
    final var deletionRecord =
        withBatchOperationReference(
            FIXTURES.getRejectedHistoryDeletionRecord(
                HistoryDeletionIntent.DELETE, resourceKey, HistoryDeletionType.DECISION_INSTANCE),
            batchOperationKey);

    // when
    exporter.export(deletionRecord);

    // then
    final var results = searchBatchOperationItems(resourceKey);
    final var items = results.items();
    assertThat(items).hasSize(1);
    final var item = items.getFirst();
    assertThat(item.itemKey()).isEqualTo(resourceKey);
    assertThat(item.processInstanceKey()).isNull();
    assertThat(item.rootProcessInstanceKey()).isNull();
    assertThat(item.operationType()).isEqualTo(BatchOperationType.DELETE_DECISION_INSTANCE);
    assertThat(item.state()).isEqualTo(BatchOperationItemState.FAILED);
  }

  @Test
  public void shouldUpsertBatchOperationItemForResolvedIncidentThatRelatesToBatchOperation() {
    // given
    final var batchOperationKey =
        givenBatchOperationCreatedAndActivated(
            io.camunda.zeebe.protocol.record.value.BatchOperationType.RESOLVE_INCIDENT);

    final var incidentKey = 1142L;
    final var processInstanceKey = 1151L;
    final var rootProcessInstanceKey = 1162L;
    final var elementInstanceKey = 1173L;
    final var incidentRecord =
        withBatchOperationReference(
            FIXTURES.getIncidentRecord(
                IncidentIntent.RESOLVED,
                incidentKey,
                processInstanceKey,
                rootProcessInstanceKey,
                elementInstanceKey),
            batchOperationKey);

    // when
    exporter.export(incidentRecord);

    // then
    final var results = searchBatchOperationItems(incidentKey);
    final var items = results.items();
    assertThat(items).hasSize(1);
    final var item = items.getFirst();
    assertThat(item.itemKey()).isEqualTo(incidentKey);
    assertThat(item.processInstanceKey()).isEqualTo(processInstanceKey);
    assertThat(item.rootProcessInstanceKey()).isEqualTo(rootProcessInstanceKey);
    assertThat(item.operationType()).isEqualTo(BatchOperationType.RESOLVE_INCIDENT);
    assertThat(item.state()).isEqualTo(BatchOperationItemState.COMPLETED);
  }

  @Test
  public void
      shouldNotUpsertBatchOperationItemForResolvedIncidentThatDoesNotRelateBatchOperation() {
    // given
    final var incidentKey = 1042L;
    final var processInstanceKey = 1051L;
    final var rootProcessInstanceKey = 1062L;
    final var elementInstanceKey = 1073L;
    final var incidentRecord =
        FIXTURES.getIncidentRecord(
            IncidentIntent.RESOLVED,
            incidentKey,
            processInstanceKey,
            rootProcessInstanceKey,
            elementInstanceKey);

    // when
    exporter.export(incidentRecord);

    // then
    final var results = searchBatchOperationItems(incidentKey);
    final var items = results.items();
    assertThat(items).isEmpty();
  }

  @Test
  public void shouldExportJob() {
    // given
    final Record<RecordValue> jobCreatedRecord =
        ImmutableRecord.builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.JOB))
            .withIntent(JobIntent.CREATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .build();

    // when
    exporter.export(jobCreatedRecord);

    // then
    final var job = rdbmsService.getJobReader().findOne(jobCreatedRecord.getKey());
    assertThat(job).isNotNull();
    assertThat(job.get().rootProcessInstanceKey())
        .isEqualTo(((JobRecordValue) jobCreatedRecord.getValue()).getRootProcessInstanceKey());
  }

  @Test
  public void shouldWriteToAuditLog() {
    // given
    final var processInstanceCreationRecord =
        ImmutableRecord.<ProcessInstanceCreationRecordValue>builder()
            .from(RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS_INSTANCE_CREATION))
            .withRecordType(RecordType.EVENT)
            .withIntent(ProcessInstanceCreationIntent.CREATED)
            .withAuthorizations(Map.of(Authorization.AUTHORIZED_USERNAME, "user"))
            .withPosition(FIXTURES.nextPosition())
            .withPartitionId(1)
            .withTimestamp(System.currentTimeMillis())
            .build();

    // when
    exporter.export(processInstanceCreationRecord);

    // then
    final var recordValue = processInstanceCreationRecord.getValue();
    final var results =
        rdbmsService
            .getAuditLogReader()
            .search(
                AuditLogQuery.of(
                    b ->
                        b.filter(f -> f.processInstanceKeys(recordValue.getProcessInstanceKey()))));
    final var items = results.items();
    assertThat(items).hasSize(1);
    final var auditLog = items.getFirst();
    assertThat(auditLog.processInstanceKey()).isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(auditLog.rootProcessInstanceKey())
        .isEqualTo(recordValue.getRootProcessInstanceKey());
    assertThat(auditLog.entityType()).isEqualTo(AuditLogEntityType.PROCESS_INSTANCE);
    assertThat(auditLog.operationType()).isEqualTo(AuditLogOperationType.CREATE);
    assertThat(auditLog.result()).isEqualTo(AuditLogOperationResult.SUCCESS);
    assertThat(auditLog.category()).isEqualTo(AuditLogOperationCategory.DEPLOYED_RESOURCES);
  }

  @Test
  public void shouldNotQueueFormTwiceWhenLaterHandlerFailsAndRecordIsRetried() {
    // given - the form handler succeeds, a handler registered after it fails once
    final var retryController = new ExporterTestController();
    final var retryConfiguration =
        new ExporterConfiguration("handler-retry-test", Map.of("queueSize", 0))
            .instantiate(io.camunda.exporter.rdbms.ExporterConfiguration.class);
    final var writerConfig =
        retryConfiguration.createRdbmsWriterConfig(
            1, DEFAULT_PHYSICAL_TENANT_ID, InstantSource.system());
    final var rdbmsWriters = rdbmsService.createWriter(writerConfig);
    final var historyCleanupService =
        new HistoryCleanupService(
            writerConfig, rdbmsWriters, rdbmsService.getProcessInstanceReader());
    final var historyDeletionService =
        new HistoryDeletionService(
            rdbmsWriters,
            rdbmsService.getHistoryDeletionDbReader(),
            rdbmsService.getProcessInstanceReader(),
            rdbmsService.getDecisionInstanceReader(),
            new HistoryDeletionConfig(Duration.ofSeconds(1), Duration.ofMinutes(5), 100, 10_000),
            InstantSource.system());

    final var failOnce = new AtomicBoolean(true);
    final RdbmsExportHandler<Form> failingOnceHandler =
        new RdbmsExportHandler<>() {
          @Override
          public boolean canExport(final Record<Form> record) {
            return true;
          }

          @Override
          public void export(final Record<Form> record) {
            if (failOnce.getAndSet(false)) {
              throw new IllegalStateException("transient failure of a later handler");
            }
          }
        };

    final var retryExporter =
        new RdbmsExporter.Builder()
            .partitionId(1)
            .physicalTenantId(DEFAULT_PHYSICAL_TENANT_ID)
            .flushInterval(retryConfiguration.getFlushInterval())
            .queueSize(0)
            .rdbmsWriter(rdbmsWriters)
            .rdbmsSchemaManagerRegistry(rdbmsSchemaManagerRegistry)
            .historyCleanupService(historyCleanupService)
            .historyDeletionService(historyDeletionService)
            .replicationControllerFactory(ReplicationControllerFactory.noop())
            .withHandler(ValueType.FORM, new FormExportHandler(rdbmsWriters.getFormWriter()))
            .withHandler(ValueType.FORM, failingOnceHandler)
            .build();
    retryExporter.open(retryController);

    try {
      final var record = FIXTURES.getFormCreatedRecord();

      // when - the first delivery fails in the second handler, the record is redelivered
      assertThatThrownBy(() -> retryExporter.export(record))
          .isInstanceOf(IllegalStateException.class);
      retryExporter.export(record);

      // then - the flush succeeded (no duplicate key) and the form exists
      final var formKey = ((Form) record.getValue()).getFormKey();
      assertThat(rdbmsService.getFormReader().findOne(formKey)).isNotEmpty();
      assertThat(exporterPositionMapper.findOne(1).lastExportedPosition())
          .isEqualTo(record.getPosition());
    } finally {
      retryExporter.close();
    }
  }

  @Test
  public void shouldFillElementNameFromDistributedDeploymentOnOtherPartition() {
    // given - an exporter on a partition other than the deployment partition; the process
    // definition is not in the database, as if partition 1 had not flushed it yet
    final var partitionId = 3;
    final var otherPartitionController = new ExporterTestController();
    final var otherPartitionConfiguration =
        new ExporterConfiguration("other-partition-test", Map.of("queueSize", 0));
    final var otherPartitionExporter =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            rdbmsSchemaManagerRegistry,
            Map.of(
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                otherPartitionConfiguration.instantiate(
                    io.camunda.exporter.rdbms.ExporterConfiguration.class)));
    otherPartitionExporter.configure(
        new ExporterContext(
            null,
            otherPartitionConfiguration,
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, partitionId),
            "",
            null,
            Mockito.mock(MeterRegistry.class, Mockito.RETURNS_DEEP_STUBS),
            InstantSource.system()));
    otherPartitionExporter.open(otherPartitionController);

    try {
      final var processDefinitionKey = nextKey();
      final var bpmnProcessId = "distributed-process-" + processDefinitionKey;
      final var model =
          Bpmn.createExecutableProcess(bpmnProcessId)
              .startEvent("start")
              .serviceTask("task")
              .name("Distributed task")
              .zeebeJobType("work")
              .endEvent()
              .done();
      // explicit positions: this exporter runs on its own partition, so the shared fixture
      // position counter (checked for partition 1 in tearDown) must not advance
      final var generatedProcess = RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS);
      final var processRecord =
          ImmutableRecord.<RecordValue>builder()
              .from(generatedProcess)
              .withIntent(ProcessIntent.CREATED)
              .withPosition(1L)
              .withPartitionId(partitionId)
              .withTimestamp(System.currentTimeMillis())
              .withValue(
                  ImmutableProcess.builder()
                      .from((Process) generatedProcess.getValue())
                      .withProcessDefinitionKey(processDefinitionKey)
                      .withBpmnProcessId(bpmnProcessId)
                      .withVersion(1)
                      .withResource(Bpmn.convertToString(model).getBytes(StandardCharsets.UTF_8))
                      .build())
              .build();
      final var generatedElement =
          RecordFixtures.FACTORY.generateRecord(ValueType.PROCESS_INSTANCE);
      final var elementRecord =
          ImmutableRecord.<RecordValue>builder()
              .from(generatedElement)
              .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING)
              .withPosition(2L)
              .withPartitionId(partitionId)
              .withTimestamp(System.currentTimeMillis())
              .withValue(
                  ImmutableProcessInstanceRecordValue.builder()
                      .from((ProcessInstanceRecordValue) generatedElement.getValue())
                      .withProcessDefinitionKey(processDefinitionKey)
                      .withBpmnProcessId(bpmnProcessId)
                      .withElementId("task")
                      .withBpmnElementType(BpmnElementType.SERVICE_TASK)
                      .withVersion(1)
                      .withElementInstancePath(List.of(List.of(1L, 2L)))
                      .build())
              .build();

      // when - the distributed deployment and then an element of the process are exported
      otherPartitionExporter.export(processRecord);
      otherPartitionExporter.export(elementRecord);

      // then - the element got its name, and only the deployment partition writes the definition
      assertThat(rdbmsService.getFlowNodeInstanceReader().findOne(elementRecord.getKey()))
          .hasValueSatisfying(
              element -> assertThat(element.flowNodeName()).isEqualTo("Distributed task"));
      assertThat(rdbmsService.getProcessDefinitionReader().findOne(processDefinitionKey)).isEmpty();
    } finally {
      otherPartitionExporter.close();
    }
  }

  @Test
  public void shouldUpdatePositionForIgnoredRecordsWithIntervalFlush() {
    // given - create a separate exporter with interval-based flush (queueSize > 0, not per-record)
    // Use partitionId=2 to avoid interfering with other tests that use partitionId=1
    final var intervalController = new ExporterTestController();
    final var intervalConfiguration =
        new ExporterConfiguration("interval-flush-test", Map.of("queueSize", 100));
    final var intervalExporter =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            rdbmsSchemaManagerRegistry,
            Map.of(
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                intervalConfiguration.instantiate(
                    io.camunda.exporter.rdbms.ExporterConfiguration.class)));
    intervalExporter.configure(
        new ExporterContext(
            null,
            intervalConfiguration,
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 2),
            "",
            null,
            Mockito.mock(MeterRegistry.class, Mockito.RETURNS_DEEP_STUBS),
            InstantSource.system()));
    intervalExporter.open(intervalController);
    try {
      // a record with ValueType.TIMER has no registered handler: the exporter updates lastPosition
      // for it but does not enqueue any data write operations (the record is skipped for data
      // export)
      final var skippedRecord =
          ImmutableRecord.<RecordValue>builder()
              .from(RecordFixtures.FACTORY.generateRecord(ValueType.TIMER))
              .withPosition(42L)
              .withPartitionId(2)
              .withTimestamp(System.currentTimeMillis())
              .build();

      // when - export the record (no handler → no data queued, but lastPosition is still updated)
      intervalExporter.export(skippedRecord);

      // then - trigger the scheduled interval flush (flushInterval defaults to 500ms)
      intervalController.runScheduledTasks(Duration.ofSeconds(1));

      // then - broker position is updated even though no data handler processed the record
      assertThat(intervalController.getPosition()).isEqualTo(42L);

      // then - RDBMS position is updated: the pre-flush listener adds the position update
      // to the queue before the empty-queue check, so it is persisted even though the queue
      // contained no data writes
      final var rdbmsPosition = exporterPositionMapper.findOne(2);
      assertThat(rdbmsPosition).isNotNull();
      assertThat(rdbmsPosition.lastExportedPosition()).isEqualTo(42L);
    } finally {
      intervalExporter.close();
    }
  }

  @Test
  public void shouldExportUserTaskUpdatesOfSeveralUserTasksWithinOneFlush() {
    // given - an exporter that batches records into interval flushes instead of flushing each one
    final var batchingController = new ExporterTestController();
    final var batchingConfiguration =
        new ExporterConfiguration("user-task-batching-test", Map.of("queueSize", 100));
    final var batchingExporter =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            rdbmsSchemaManagerRegistry,
            Map.of(
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                batchingConfiguration.instantiate(
                    io.camunda.exporter.rdbms.ExporterConfiguration.class)));
    batchingExporter.configure(
        new ExporterContext(
            null,
            batchingConfiguration,
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1),
            "",
            null,
            Mockito.mock(MeterRegistry.class, Mockito.RETURNS_DEEP_STUBS),
            InstantSource.system()));
    batchingExporter.open(batchingController);
    try {
      final var taskA = FIXTURES.getUserTaskCreatingRecord();
      final var taskB = FIXTURES.getUserTaskCreatingRecord();

      // when - both user tasks are created and their candidates are replaced, task A twice
      batchingExporter.export(taskA);
      batchingExporter.export(taskB);
      batchingExporter.export(userTaskUpdated(taskA, "a1"));
      batchingExporter.export(userTaskUpdated(taskB, "b1"));
      batchingExporter.export(userTaskUpdated(taskA, "a2"));
      batchingController.runScheduledTasks(Duration.ofSeconds(1));

      // then - each user task has the candidates of its last update
      assertThat(batchingController.getPosition()).isEqualTo(FIXTURES.currentPosition());
      final var userTaskA = rdbmsService.getUserTaskReader().findOne(userTaskKey(taskA));
      assertThat(userTaskA).isNotEmpty();
      assertThat(userTaskA.get().candidateUsers()).containsExactly("a2-user");
      assertThat(userTaskA.get().candidateGroups()).containsExactly("a2-group");
      final var userTaskB = rdbmsService.getUserTaskReader().findOne(userTaskKey(taskB));
      assertThat(userTaskB).isNotEmpty();
      assertThat(userTaskB.get().candidateUsers()).containsExactly("b1-user");
      assertThat(userTaskB.get().candidateGroups()).containsExactly("b1-group");
    } finally {
      batchingExporter.close();
    }
  }

  @Test
  public void shouldExportGroupRecreatedWithinOneFlush() {
    // given - an exporter that batches records into interval flushes instead of flushing each one
    final var batchingController = new ExporterTestController();
    final var batchingConfiguration =
        new ExporterConfiguration("recreate-in-flush-test", Map.of("queueSize", 100));
    final var batchingExporter =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            rdbmsSchemaManagerRegistry,
            Map.of(
                PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID,
                batchingConfiguration.instantiate(
                    io.camunda.exporter.rdbms.ExporterConfiguration.class)));
    batchingExporter.configure(
        new ExporterContext(
            null,
            batchingConfiguration,
            new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 1),
            "",
            null,
            Mockito.mock(MeterRegistry.class, Mockito.RETURNS_DEEP_STUBS),
            InstantSource.system()));
    batchingExporter.open(batchingController);
    try {
      final var groupId = "recreated-group-" + UUID.randomUUID();

      // when - the group is created, deleted and created again before the next flush
      batchingExporter.export(groupRecord(groupId, "first", GroupIntent.CREATED));
      batchingExporter.export(groupRecord(groupId, "first", GroupIntent.DELETED));
      batchingExporter.export(groupRecord(groupId, "second", GroupIntent.CREATED));
      batchingController.runScheduledTasks(Duration.ofSeconds(1));

      // then - the flush succeeded and the group exists with the values of the second creation
      assertThat(batchingController.getPosition()).isEqualTo(FIXTURES.currentPosition());
      final var group = rdbmsService.getGroupReader().findOne(groupId);
      assertThat(group).isNotEmpty();
      assertThat(group.get().name()).isEqualTo("second");
    } finally {
      batchingExporter.close();
    }
  }

  @ParameterizedTest
  @ValueSource(longs = {-2L, 2L})
  public void shouldThrowWhenRdbmsPositionDiffersFromExpected(final long positionDifference) {
    // given
    for (int i = 0; i <= 5; i++) {
      final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
      exporter.export(processInstanceRecord);
    }

    // when
    final long currentPosition = FIXTURES.currentPosition();
    final long tamperedPosition = FIXTURES.currentPosition() + positionDifference;

    tamperExporterPosition(tamperedPosition);
    final var processInstanceRecord = FIXTURES.getProcessInstanceStartedRecord();
    assertThatThrownBy(() -> exporter.export(processInstanceRecord))
        .isInstanceOf(ExporterException.class)
        .satisfies(
            ex ->
                assertThat(((ExporterException) ex).getCompensation())
                    .isEqualTo(ExporterException.Compensation.REOPEN))
        .hasCauseInstanceOf(ExporterPositionMismatchException.class)
        .rootCause()
        .hasMessageContaining("partition 1")
        .hasMessageContaining("expected " + currentPosition)
        .hasMessageContaining(String.valueOf(tamperedPosition));

    // cleanup because the H2 is shared
    FIXTURES.resetPosition(currentPosition);
    tamperExporterPosition(currentPosition);
  }

  private void tamperExporterPosition(final long tamperedPosition) {
    final var position = exporterPositionMapper.findOne(1);
    exporterPositionMapper.update(
        new ExporterPositionModel(
            position.partitionId(),
            position.exporter(),
            tamperedPosition,
            position.created(),
            position.lastUpdated()));
  }

  private static void verifyRootProcessInstanceKey(
      final ProcessInstanceEntity processInstance,
      final ImmutableRecord<RecordValue> processInstanceRecord) {
    assertThat(processInstance.rootProcessInstanceKey())
        .isEqualTo(getProcessInstanceRootProcessInstanceKey(processInstanceRecord));
  }

  private static void verifyRootProcessInstanceKey(
      final FlowNodeInstanceEntity flowNodeInstance,
      final ImmutableRecord<RecordValue> processInstanceRecord) {
    assertThat(flowNodeInstance.rootProcessInstanceKey())
        .isEqualTo(getProcessInstanceRootProcessInstanceKey(processInstanceRecord));
  }

  private void verifyRootProcessInstanceKey(
      final SequenceFlowEntity sequenceFlow,
      final ImmutableRecord<RecordValue> processInstanceRecord) {
    assertThat(sequenceFlow.rootProcessInstanceKey())
        .isEqualTo(getProcessInstanceRootProcessInstanceKey(processInstanceRecord));
  }

  private static long getProcessInstanceRootProcessInstanceKey(final Record<RecordValue> record) {
    return ((ProcessInstanceRecordValue) record.getValue()).getRootProcessInstanceKey();
  }

  private long givenBatchOperationCreatedAndActivated(
      final io.camunda.zeebe.protocol.record.value.BatchOperationType batchOperationType) {
    final Record<BatchOperationCreationRecordValue> record =
        RecordFixtures.FACTORY.generateRecord(ValueType.BATCH_OPERATION_CREATION);
    final var batchOperationCreationRecord =
        ImmutableRecord.<BatchOperationCreationRecordValue>builder()
            .from(record)
            .withIntent(BatchOperationIntent.CREATED)
            .withTimestamp(System.currentTimeMillis())
            .withPosition(FIXTURES.nextPosition())
            .withValue(
                ImmutableBatchOperationCreationRecordValue.builder()
                    .from(record.getValue())
                    .withBatchOperationKey(record.getKey())
                    .withBatchOperationType(batchOperationType)
                    .build())
            .build();
    final long batchOperationKey = batchOperationCreationRecord.getKey();
    final var batchOperationInitializationRecord =
        FIXTURES.getBatchOperationInitializedRecord(batchOperationKey);

    exporter.export(batchOperationCreationRecord);
    exporter.export(batchOperationInitializationRecord);

    return batchOperationKey;
  }

  private <T extends RecordValue> Record<T> withBatchOperationReference(
      final Record<T> record, final long batchOperationKey) {
    return ImmutableRecord.<T>builder()
        .from(record)
        .withBatchOperationReference(batchOperationKey)
        .withPosition(FIXTURES.nextPosition())
        .build();
  }

  private SearchQueryResult<BatchOperationItemEntity> searchBatchOperationItems(
      final long itemKey) {
    return rdbmsService
        .getBatchOperationItemReader()
        .search(BatchOperationItemQuery.of(b -> b.filter(f -> f.itemKeys(itemKey))));
  }

  private static long userTaskKey(final ImmutableRecord<RecordValue> userTaskRecord) {
    return ((UserTaskRecordValue) userTaskRecord.getValue()).getUserTaskKey();
  }

  private static ImmutableRecord<RecordValue> userTaskUpdated(
      final ImmutableRecord<RecordValue> userTaskRecord, final String candidatePrefix) {
    return ImmutableRecord.builder()
        .from(userTaskRecord)
        .withIntent(UserTaskIntent.UPDATED)
        .withPosition(FIXTURES.nextPosition())
        .withValue(
            ImmutableUserTaskRecordValue.builder()
                .from((UserTaskRecordValue) userTaskRecord.getValue())
                .withCandidateUsersList(List.of(candidatePrefix + "-user"))
                .withCandidateGroupsList(List.of(candidatePrefix + "-group"))
                .build())
        .build();
  }

  private static ImmutableRecord<RecordValue> groupRecord(
      final String groupId, final String name, final GroupIntent intent) {
    final var record = FIXTURES.getGroupRecord(groupId, intent);
    return ImmutableRecord.builder()
        .from(record)
        .withValue(
            ImmutableGroupRecordValue.builder()
                .from((GroupRecordValue) record.getValue())
                .withName(name)
                .build())
        .build();
  }

  private Record<RecordValue> variableRecord(
      final VariableIntent intent,
      final long variableKey,
      final String value,
      final VariableSourceValue source,
      final Map<String, Object> authorizations) {
    final var processInstanceKey = variableKey + 1;
    final var recordValue =
        ImmutableVariableRecordValue.builder()
            .from(RecordFixtures.FACTORY.generateObject(VariableRecordValue.class))
            .withName("history-" + variableKey)
            .withValue(value)
            .withScopeKey(processInstanceKey)
            .withProcessInstanceKey(processInstanceKey)
            .withRootProcessInstanceKey(processInstanceKey)
            .withProcessDefinitionKey(variableKey + 2)
            .withBpmnProcessId("history-process")
            .withTenantId("<default>")
            .withStorageOrdinal(StorageOrdinalRelated.NOT_ORDINAL_CONTROLLED)
            .withSource(source)
            .build();
    // the factory seeds a random agent and identity, so the record is built here without them
    return ImmutableRecord.<RecordValue>builder()
        .withRecordType(RecordType.EVENT)
        .withValueType(ValueType.VARIABLE)
        .withIntent(intent)
        .withPartitionId(1)
        .withPosition(FIXTURES.nextPosition())
        .withKey(variableKey)
        .withTimestamp(System.currentTimeMillis())
        .withAuthorizations(authorizations)
        .withValue(recordValue)
        .build();
  }

  // TODO camunda/pdp-3517-variable-trace#158: read the rows with VariableHistoryDbReader once it
  // can search. It applies the table prefix, while this query assumes none, as this IT sets none.
  private List<HistoryRow> historyRowsOf(final long variableKey) throws SQLException {
    try (final var connection = dataSource.getConnection();
        final var statement =
            connection.prepareStatement(
                "SELECT VARIABLE_HISTORY_ITEM_KEY, VAR_VALUE, OPERATION_TYPE,"
                    + " VARIABLE_OPERATION_TYPE, ELEMENT_INSTANCE_KEY, ELEMENT_ID, ACTOR_TYPE,"
                    + " ACTOR_ID FROM VARIABLE_HISTORY WHERE VAR_KEY = ?"
                    + " ORDER BY VARIABLE_HISTORY_ITEM_KEY")) {
      statement.setLong(1, variableKey);
      try (final var resultSet = statement.executeQuery()) {
        final var rows = new ArrayList<HistoryRow>();
        while (resultSet.next()) {
          rows.add(
              new HistoryRow(
                  resultSet.getLong("VARIABLE_HISTORY_ITEM_KEY"),
                  resultSet.getString("VAR_VALUE"),
                  resultSet.getString("OPERATION_TYPE"),
                  resultSet.getString("VARIABLE_OPERATION_TYPE"),
                  resultSet.getObject("ELEMENT_INSTANCE_KEY", Long.class),
                  resultSet.getString("ELEMENT_ID"),
                  resultSet.getString("ACTOR_TYPE"),
                  resultSet.getString("ACTOR_ID")));
        }
        return rows;
      }
    }
  }

  /** The columns of one variable history row, as stored. */
  private record HistoryRow(
      long itemKey,
      String value,
      String operationType,
      String variableOperationType,
      Long elementInstanceKey,
      String elementId,
      String actorType,
      String actorId) {}
}
