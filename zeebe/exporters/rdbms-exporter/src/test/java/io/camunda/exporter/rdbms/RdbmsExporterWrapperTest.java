/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.db.rdbms.RdbmsSchemaManagerRegistry;
import io.camunda.db.rdbms.RdbmsService;
import io.camunda.db.rdbms.RdbmsServiceFactory;
import io.camunda.db.rdbms.read.replication.ReplicationLagProviderFactory;
import io.camunda.db.rdbms.read.replication.ReplicationLsnProviderFactory;
import io.camunda.db.rdbms.write.RdbmsWriterConfig;
import io.camunda.db.rdbms.write.RdbmsWriters;
import io.camunda.exporter.rdbms.ExporterConfiguration.ReplicationConfiguration.ReplicationType;
import io.camunda.exporter.rdbms.handlers.AuditLogExportHandler;
import io.camunda.exporter.rdbms.handlers.ProcessInstanceExportHandler;
import io.camunda.exporter.rdbms.handlers.VariableExportHandler;
import io.camunda.exporter.rdbms.handlers.VariableHistoryExportHandler;
import io.camunda.zeebe.exporter.api.context.Context;
import io.camunda.zeebe.exporter.api.context.Controller;
import io.camunda.zeebe.exporter.common.auditlog.transformers.AuthorizationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.BatchOperationCreationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.BatchOperationLifecycleManagementAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.DecisionAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.DecisionEvaluationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.DecisionRequirementsRecordAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.FormAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.GroupAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.GroupEntityAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.HistoryDeletionAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.IncidentResolutionAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.JobAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.MappingRuleAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProbeAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessDefinitionSuspensionAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessInstanceCancelAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessInstanceCreationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessInstanceMigrationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessInstanceModificationAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ProcessInstanceSuspendResumeAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.ResourceAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.RoleAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.RoleEntityAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.TenantAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.TenantEntityAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.UserAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.UserTaskAuditLogTransformer;
import io.camunda.zeebe.exporter.common.auditlog.transformers.VariableAddUpdateAuditLogTransformer;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class RdbmsExporterWrapperTest {

  @Test
  public void shouldFailWithInvalidConfiguration() {
    // given
    final var configuration = new ExporterConfiguration();
    configuration.setFlushInterval(Duration.ofMillis(-1000));
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            mock(RdbmsServiceFactory.class),
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));

    // when
    assertThatThrownBy(() -> exporterWrapper.configure(context))
        .hasMessageContaining("flushInterval must be a positive duration");
  }

  @Test
  public void shouldFailWhenNoConfigurationForPhysicalTenant() {
    // given
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    when(context.getPhysicalTenantId()).thenReturn("unknowntenant");

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            mock(RdbmsServiceFactory.class),
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", new ExporterConfiguration()));

    // when / then
    assertThatThrownBy(() -> exporterWrapper.configure(context))
        .hasMessageContaining(
            "No RDBMS exporter configuration for physical tenant 'unknowntenant'");
  }

  @ParameterizedTest
  @EnumSource(
      value = ReplicationType.class,
      names = {"LOG_SEQ", "TIME_LAG"})
  public void shouldCreateReplicationProviderOnOpen(final ReplicationType replicationType) {
    // given
    final var configuration = new ExporterConfiguration();
    configuration.getAsyncReplication().setEnabled(true);
    configuration.getAsyncReplication().setType(replicationType);
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final Controller controller = mock(Controller.class);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final ReplicationLsnProviderFactory replicationLsnProviderFactory =
        mock(ReplicationLsnProviderFactory.class);
    final ReplicationLagProviderFactory replicationLagProviderFactory =
        mock(ReplicationLagProviderFactory.class);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsSchemaManagerRegistry schemaManagerRegistry = mock(RdbmsSchemaManagerRegistry.class);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);
    when(rdbmsService.getReplicationLsnProviderFactory()).thenReturn(replicationLsnProviderFactory);
    when(rdbmsService.getReplicationLagProviderFactory()).thenReturn(replicationLagProviderFactory);
    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);
    when(schemaManagerRegistry.isInitialized("tenanta")).thenReturn(true);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory, schemaManagerRegistry, Map.of("tenanta", configuration));

    // when
    exporterWrapper.configure(context);

    // then
    verify(replicationLsnProviderFactory, never()).create();
    verify(replicationLagProviderFactory, never()).create();

    // when
    try {
      exporterWrapper.open(controller);
    } finally {
      exporterWrapper.close();
    }

    // then
    switch (replicationType) {
      case LOG_SEQ -> verify(replicationLsnProviderFactory).create();
      case TIME_LAG -> verify(replicationLagProviderFactory).create();
      default -> throw new IllegalStateException("Unexpected replication type: " + replicationType);
    }
  }

  @Test
  public void shouldUseConfigurationOfTheContextPhysicalTenant() {
    // given - two physical tenants with different queue sizes
    final var tenantAConfig = new ExporterConfiguration();
    tenantAConfig.setQueueSize(7);
    final var tenantBConfig = new ExporterConfiguration();
    tenantBConfig.setQueueSize(13);

    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);
    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenantb");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", tenantAConfig, "tenantb", tenantBConfig));

    // when
    exporterWrapper.configure(context);

    // then - the writer config uses the context tenant's (tenant-b) queue size
    final ArgumentCaptor<RdbmsWriterConfig> configCaptor =
        ArgumentCaptor.forClass(RdbmsWriterConfig.class);
    verify(rdbmsService).createWriter(configCaptor.capture());
    assertThat(configCaptor.getValue().queueSize()).isEqualTo(13);
  }

  @Test
  public void shouldRegisterAuditLogHandlers() {
    // given
    final var configuration = new ExporterConfiguration();
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);

    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));

    // when
    exporterWrapper.configure(context);

    // then - verify that audit log handlers are registered
    final var registeredHandlers = exporterWrapper.getExporter().getRegisteredHandlers();

    final Map<Class<?>, ValueType> expectedTransformers =
        Map.ofEntries(
            Map.entry(AuthorizationAuditLogTransformer.class, ValueType.AUTHORIZATION),
            Map.entry(
                BatchOperationCreationAuditLogTransformer.class,
                ValueType.BATCH_OPERATION_CREATION),
            Map.entry(
                BatchOperationLifecycleManagementAuditLogTransformer.class,
                ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT),
            Map.entry(DecisionAuditLogTransformer.class, ValueType.DECISION),
            Map.entry(DecisionEvaluationAuditLogTransformer.class, ValueType.DECISION_EVALUATION),
            Map.entry(
                DecisionRequirementsRecordAuditLogTransformer.class,
                ValueType.DECISION_REQUIREMENTS),
            Map.entry(FormAuditLogTransformer.class, ValueType.FORM),
            Map.entry(GroupAuditLogTransformer.class, ValueType.GROUP),
            Map.entry(GroupEntityAuditLogTransformer.class, ValueType.GROUP),
            Map.entry(HistoryDeletionAuditLogTransformer.class, ValueType.HISTORY_DELETION),
            Map.entry(IncidentResolutionAuditLogTransformer.class, ValueType.INCIDENT),
            Map.entry(MappingRuleAuditLogTransformer.class, ValueType.MAPPING_RULE),
            Map.entry(ProcessInstanceCancelAuditLogTransformer.class, ValueType.PROCESS_INSTANCE),
            Map.entry(
                ProcessInstanceCreationAuditLogTransformer.class,
                ValueType.PROCESS_INSTANCE_CREATION),
            Map.entry(
                ProcessInstanceMigrationAuditLogTransformer.class,
                ValueType.PROCESS_INSTANCE_MIGRATION),
            Map.entry(
                ProcessInstanceModificationAuditLogTransformer.class,
                ValueType.PROCESS_INSTANCE_MODIFICATION),
            Map.entry(
                ProcessInstanceSuspendResumeAuditLogTransformer.class, ValueType.PROCESS_INSTANCE),
            Map.entry(ProcessAuditLogTransformer.class, ValueType.PROCESS),
            Map.entry(
                ProcessDefinitionSuspensionAuditLogTransformer.class,
                ValueType.PROCESS_DEFINITION_SUSPENSION),
            Map.entry(ResourceAuditLogTransformer.class, ValueType.RESOURCE),
            Map.entry(RoleAuditLogTransformer.class, ValueType.ROLE),
            Map.entry(RoleEntityAuditLogTransformer.class, ValueType.ROLE),
            Map.entry(TenantAuditLogTransformer.class, ValueType.TENANT),
            Map.entry(TenantEntityAuditLogTransformer.class, ValueType.TENANT),
            Map.entry(UserAuditLogTransformer.class, ValueType.USER),
            Map.entry(UserTaskAuditLogTransformer.class, ValueType.USER_TASK),
            Map.entry(JobAuditLogTransformer.class, ValueType.JOB),
            Map.entry(ProbeAuditLogTransformer.class, ValueType.PROBE),
            Map.entry(VariableAddUpdateAuditLogTransformer.class, ValueType.VARIABLE));

    // Check that all expected AuditLogExportHandlers are registered
    assertAuditLogExportPresent(registeredHandlers, expectedTransformers);

    // Verify that the exact number audit log handlers are registered
    final long auditLogHandlerCount =
        registeredHandlers.values().stream()
            .flatMap(java.util.List::stream)
            .filter(AuditLogExportHandler.class::isInstance)
            .count();

    assertThat(auditLogHandlerCount)
        .as("Should have exactly " + expectedTransformers.size() + " audit log handlers registered")
        .isEqualTo(expectedTransformers.size());
  }

  @Test
  public void shouldRegisterTheVariableHistoryHandlerNextToTheVariableHandler() {
    // given
    final var configuration = new ExporterConfiguration();

    // when
    final var handlers = registeredHandlersOf(configuration).get(ValueType.VARIABLE);

    // then
    assertThat(handlers).filteredOn(VariableHistoryExportHandler.class::isInstance).hasSize(1);
    assertThat(handlers).anyMatch(VariableExportHandler.class::isInstance);
  }

  @Test
  public void shouldNotRegisterTheVariableHistoryHandlerWhenItsSwitchIsOff() {
    // given
    final var configuration = new ExporterConfiguration();
    configuration.getAuditLog().setVariableHistoryEnabled(false);

    // when
    final var handlers = registeredHandlersOf(configuration).get(ValueType.VARIABLE);

    // then the audit log handler of the variable and the variable handler are still there
    assertThat(handlers).noneMatch(VariableHistoryExportHandler.class::isInstance);
    assertThat(handlers).anyMatch(AuditLogExportHandler.class::isInstance);
    assertThat(handlers).anyMatch(VariableExportHandler.class::isInstance);
  }

  @Test
  public void shouldNotRegisterTheVariableHistoryHandlerWhenTheAuditLogIsDisabled() {
    // given the history follows the audit log check, as in the ES exporter
    final var configuration = new ExporterConfiguration();
    configuration.getAuditLog().setEnabled(false);

    // when
    final var handlers = registeredHandlersOf(configuration).get(ValueType.VARIABLE);

    // then
    assertThat(handlers).noneMatch(VariableHistoryExportHandler.class::isInstance);
    assertThat(handlers).anyMatch(VariableExportHandler.class::isInstance);
  }

  @Test
  public void shouldRegisterPartition1OnlyHandlersWhenOnPartition1() {
    // given
    final var configuration = new ExporterConfiguration();
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);

    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));

    // when
    exporterWrapper.configure(context);

    // then - verify that partition 1 specific handlers are registered
    final var registeredHandlers = exporterWrapper.getExporter().getRegisteredHandlers();

    assertThat(registeredHandlers)
        .as("Should register PROCESS handler on partition 1")
        .containsKey(ValueType.PROCESS);
    assertThat(registeredHandlers)
        .as("Should register CASE handler on every partition")
        .containsKey(ValueType.CASE);
    assertThat(registeredHandlers)
        .as("Should register CASE_STAGE handler on every partition")
        .containsKey(ValueType.CASE_STAGE);
    assertThat(registeredHandlers.getOrDefault(ValueType.PROCESS_DEFINITION_SUSPENSION, List.of()))
        .as("Should register the audit PROCESS_DEFINITION_SUSPENSION handler only on partition 1")
        .isNotEmpty()
        .allMatch(AuditLogExportHandler.class::isInstance);
    assertThat(registeredHandlers)
        .as("Should register MAPPING_RULE handler on partition 1")
        .containsKey(ValueType.MAPPING_RULE);
    assertThat(registeredHandlers)
        .as("Should register TENANT handler on partition 1")
        .containsKey(ValueType.TENANT);
    assertThat(registeredHandlers)
        .as("Should register ROLE handler on partition 1")
        .containsKey(ValueType.ROLE);
    assertThat(registeredHandlers)
        .as("Should register USER handler on partition 1")
        .containsKey(ValueType.USER);
    assertThat(registeredHandlers)
        .as("Should register GROUP handler on partition 1")
        .containsKey(ValueType.GROUP);
    assertThat(registeredHandlers)
        .as("Should register AUTHORIZATION handler on partition 1")
        .containsKey(ValueType.AUTHORIZATION);
    assertThat(registeredHandlers)
        .as("Should register DECISION handler on partition 1")
        .containsKey(ValueType.DECISION);
    assertThat(registeredHandlers)
        .as("Should register DECISION_REQUIREMENTS handler on partition 1")
        .containsKey(ValueType.DECISION_REQUIREMENTS);
    assertThat(registeredHandlers)
        .as("Should register FORM handler on partition 1")
        .containsKey(ValueType.FORM);
    assertThat(registeredHandlers)
        .as("Should register CLUSTER_VARIABLE handler on partition 1")
        .containsKey(ValueType.CLUSTER_VARIABLE);
    assertThat(registeredHandlers)
        .as("Should register RESOURCE handler on partition 1")
        .containsKey(ValueType.RESOURCE);
    assertThat(registeredHandlers)
        .as("Should register GLOBAL_LISTENER handler on partition 1")
        .containsKey(ValueType.GLOBAL_LISTENER);
    assertThat(registeredHandlers)
        .as("Should register AGENT_DEFINITION handler on partition 1")
        .containsKey(ValueType.AGENT_DEFINITION);
  }

  @Test
  public void shouldNotRegisterPartition1OnlyHandlersWhenNotOnPartition1() {
    // given
    final var configuration = new ExporterConfiguration();
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);

    when(context.getPartitionId()).thenReturn(2);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));

    // when
    exporterWrapper.configure(context);

    // then - verify that partition 1 specific handlers are NOT registered
    final var registeredHandlers = exporterWrapper.getExporter().getRegisteredHandlers();

    // the PROCESS handler runs on every partition to fill the process cache from the distributed
    // deployment; only the deployment partition writes the definition
    assertThat(registeredHandlers)
        .as("Should register PROCESS handler on partition 2 to fill the process cache")
        .containsKey(ValueType.PROCESS);
    assertThat(registeredHandlers)
        .as("Should register CASE handler on every partition")
        .containsKey(ValueType.CASE);
    assertThat(registeredHandlers)
        .as("Should register CASE_STAGE handler on every partition")
        .containsKey(ValueType.CASE_STAGE);
    assertThat(registeredHandlers)
        .as("Should not register PROCESS_DEFINITION_SUSPENSION handler on partition 2")
        .doesNotContainKey(ValueType.PROCESS_DEFINITION_SUSPENSION);
    assertThat(registeredHandlers)
        .as("Should not register MAPPING_RULE handler on partition 2")
        .doesNotContainKey(ValueType.MAPPING_RULE);
    assertThat(registeredHandlers)
        .as("Should not register TENANT handler on partition 2")
        .doesNotContainKey(ValueType.TENANT);
    assertThat(registeredHandlers)
        .as("Should not register ROLE handler on partition 2")
        .doesNotContainKey(ValueType.ROLE);
    assertThat(registeredHandlers)
        .as("Should not register USER handler on partition 2")
        .doesNotContainKey(ValueType.USER);
    assertThat(registeredHandlers)
        .as("Should not register GROUP handler on partition 2")
        .doesNotContainKey(ValueType.GROUP);
    assertThat(registeredHandlers)
        .as("Should not register AUTHORIZATION handler on partition 2")
        .doesNotContainKey(ValueType.AUTHORIZATION);
    assertThat(registeredHandlers)
        .as("Should not register DECISION handler on partition 2")
        .doesNotContainKey(ValueType.DECISION);
    assertThat(registeredHandlers)
        .as("Should not register DECISION_REQUIREMENTS handler on partition 2")
        .doesNotContainKey(ValueType.DECISION_REQUIREMENTS);
    assertThat(registeredHandlers)
        .as("Should not register FORM handler on partition 2")
        .doesNotContainKey(ValueType.FORM);
    assertThat(registeredHandlers)
        .as("Should not register CLUSTER_VARIABLE handler on partition 1")
        .doesNotContainKey(ValueType.CLUSTER_VARIABLE);
    assertThat(registeredHandlers)
        .as("Should not register RESOURCE handler on partition 1")
        .doesNotContainKey(ValueType.RESOURCE);
    assertThat(registeredHandlers)
        .as("Should not register GLOBAL_LISTENER handler on partition 1")
        .doesNotContainKey(ValueType.GLOBAL_LISTENER);
    assertThat(registeredHandlers)
        .as("Should not register AGENT_DEFINITION handler on partition 2")
        .doesNotContainKey(ValueType.AGENT_DEFINITION);
  }

  @Test
  public void shouldPassPhysicalTenantIdFromContextToRdbmsWriterConfig() {
    // given
    final var configuration = new ExporterConfiguration();
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);

    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("mycustomtenant");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final RdbmsExporterWrapper exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("mycustomtenant", configuration));

    // when
    exporterWrapper.configure(context);

    // then - verify that the physical tenant ID from context is passed to the writer config
    final ArgumentCaptor<RdbmsWriterConfig> configCaptor =
        ArgumentCaptor.forClass(RdbmsWriterConfig.class);
    verify(rdbmsService).createWriter(configCaptor.capture());

    assertThat(configCaptor.getValue().physicalTenantId()).isEqualTo("mycustomtenant");
  }

  @Test
  public void shouldTruncateTreePathsAtTreePathSizeInsteadOfErrorMessageSize() {
    // given
    final var configuration = new ExporterConfiguration();
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsWriters.getErrorMessageSize()).thenReturn(4000);
    when(rdbmsWriters.getTreePathSize()).thenReturn(8191);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);
    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final var exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));
    exporterWrapper.configure(context);

    final var handler =
        exporterWrapper
            .getExporter()
            .getRegisteredHandlers()
            .get(ValueType.PROCESS_INSTANCE)
            .stream()
            .filter(ProcessInstanceExportHandler.class::isInstance)
            .map(ProcessInstanceExportHandler.class::cast)
            .findFirst()
            .orElseThrow();

    // a deeply nested call hierarchy whose tree path is longer than 4000 but shorter than 8191
    final var levels = 300;
    final List<List<Long>> elementInstancePath = new ArrayList<>();
    final List<Long> processDefinitionPath = new ArrayList<>();
    final List<Integer> callingElementPath = new ArrayList<>();
    for (int i = 0; i < levels; i++) {
      elementInstancePath.add(List.of(100L + i));
      processDefinitionPath.add(10L);
      callingElementPath.add(0);
    }
    final var value = mock(ProcessInstanceRecordValue.class);
    when(value.getElementInstancePath()).thenReturn(elementInstancePath);
    when(value.getProcessDefinitionPath()).thenReturn(processDefinitionPath);
    when(value.getCallingElementPath()).thenReturn(callingElementPath);
    when(value.getProcessInstanceKey()).thenReturn(100L + levels - 1);
    @SuppressWarnings("unchecked")
    final Record<ProcessInstanceRecordValue> record = mock(Record.class);
    when(record.getValue()).thenReturn(value);

    // when
    final var treePath = handler.createTreePath(record);

    // then
    assertThat(treePath.toString()).hasSizeGreaterThan(4000).hasSizeLessThan(8191);
    assertThat(treePath.toTruncatedString()).isEqualTo(treePath.toString());
  }

  private Map<ValueType, List<RdbmsExportHandler>> registeredHandlersOf(
      final ExporterConfiguration configuration) {
    final Context context = mock(Context.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsServiceFactory rdbmsServiceFactory = mock(RdbmsServiceFactory.class);
    final RdbmsService rdbmsService = mock(RdbmsService.class, Mockito.RETURNS_DEEP_STUBS);
    final RdbmsWriters rdbmsWriters = mock(RdbmsWriters.class, Mockito.RETURNS_DEEP_STUBS);
    when(rdbmsServiceFactory.createRdbmsService(Mockito.anyString(), any()))
        .thenReturn(rdbmsService);
    when(context.getPartitionId()).thenReturn(1);
    when(context.getPhysicalTenantId()).thenReturn("tenanta");
    when(rdbmsService.createWriter(any(RdbmsWriterConfig.class))).thenReturn(rdbmsWriters);

    final var exporterWrapper =
        new RdbmsExporterWrapper(
            rdbmsServiceFactory,
            mock(RdbmsSchemaManagerRegistry.class),
            Map.of("tenanta", configuration));
    exporterWrapper.configure(context);

    return exporterWrapper.getExporter().getRegisteredHandlers();
  }

  private void assertAuditLogExportPresent(
      final Map<ValueType, List<RdbmsExportHandler>> registeredHandlers,
      final Map<Class<?>, ValueType> expectedRegisteredTransformers) {
    final Map<Class<?>, ValueType> actualRegisteredHandlers = new HashMap<>();
    registeredHandlers.forEach(
        (valueType, handlers) -> {
          for (final RdbmsExportHandler<?> handler : handlers) {
            if (handler instanceof AuditLogExportHandler<?>) {
              actualRegisteredHandlers.put(
                  ((AuditLogExportHandler<?>) handler).getTransformer().getClass(), valueType);
            }
          }
        });
    assertThat(actualRegisteredHandlers)
        .as("Audit log handlers should match expected handlers")
        .containsExactlyInAnyOrderEntriesOf(expectedRegisteredTransformers);
  }
}
