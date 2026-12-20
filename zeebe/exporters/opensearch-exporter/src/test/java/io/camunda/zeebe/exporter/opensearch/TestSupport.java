/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.opensearch;

import io.camunda.zeebe.exporter.opensearch.OpensearchExporterConfiguration.IndexConfiguration;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.util.VersionUtil;
import java.util.EnumSet;
import java.util.stream.Stream;
import org.junit.jupiter.params.provider.Arguments;

/** Collection of utilities for unit and integration tests. */
final class TestSupport {

  private TestSupport() {}

  /**
   * Sets the correct indexing configuration field for the given value type. This is particularly
   * helpful for parameterized tests.
   *
   * <p>TODO: this is terrible, but the configuration is also terrible to use programmatically
   */
  @SuppressWarnings("checkstyle:innerassignment")
  static void setIndexingForValueType(
      final IndexConfiguration config, final ValueType valueType, final boolean value) {
    switch (valueType) {
      case JOB -> config.job = value;
      case DEPLOYMENT -> config.deployment = value;
      case PROCESS_INSTANCE -> config.processInstance = value;
      case PROCESS_INSTANCE_BATCH -> config.processInstanceBatch = value;
      case INCIDENT -> config.incident = value;
      case MESSAGE -> config.message = value;
      case MESSAGE_BATCH -> config.messageBatch = value;
      case MESSAGE_SUBSCRIPTION -> config.messageSubscription = value;
      case PROCESS_MESSAGE_SUBSCRIPTION -> config.processMessageSubscription = value;
      case JOB_BATCH -> config.jobBatch = value;
      case VARIABLE -> config.variable = value;
      case VARIABLE_DOCUMENT -> config.variableDocument = value;
      case PROCESS_INSTANCE_CREATION -> config.processInstanceCreation = value;
      case PROCESS_INSTANCE_MIGRATION -> config.processInstanceMigration = value;
      case PROCESS_INSTANCE_MODIFICATION -> config.processInstanceModification = value;
      case PROCESS_INSTANCE_BUSINESS_ID -> config.processInstanceBusinessId = value;
      case ERROR -> config.error = value;
      case PROCESS -> config.process = value;
      case DECISION -> config.decision = value;
      case DECISION_REQUIREMENTS -> config.decisionRequirements = value;
      case DECISION_EVALUATION -> config.decisionEvaluation = value;
      case CHECKPOINT -> config.checkpoint = value;
      case TIMER -> config.timer = value;
      case MESSAGE_START_EVENT_SUBSCRIPTION -> config.messageStartEventSubscription = value;
      case MESSAGE_START_PROCESS_INSTANCE_REQUEST ->
          config.messageStartProcessInstanceRequest = value;
      case MESSAGE_START_CORRELATION_KEY_LOCK_RELEASE ->
          config.messageStartCorrelationKeyLockRelease = value;
      case PROCESS_EVENT -> config.processEvent = value;
      case DEPLOYMENT_DISTRIBUTION -> config.deploymentDistribution = value;
      case ESCALATION -> config.escalation = value;
      case SIGNAL -> config.signal = value;
      case SIGNAL_SUBSCRIPTION -> config.signalSubscription = value;
      case RESOURCE_DELETION -> config.resourceDeletion = value;
      case COMMAND_DISTRIBUTION -> config.commandDistribution = value;
      case FORM -> config.form = value;
      case USER_TASK -> config.userTask = value;
      case COMPENSATION_SUBSCRIPTION -> config.compensationSubscription = value;
      case MESSAGE_CORRELATION -> config.messageCorrelation = value;
      case USER -> config.user = value;
      case AUTHORIZATION -> config.authorization = value;
      case BATCH_OPERATION_CREATION -> config.batchOperationCreation = value;
      case BATCH_OPERATION_CHUNK -> config.batchOperationChunk = value;
      case BATCH_OPERATION_EXECUTION -> config.batchOperationExecution = value;
      case BATCH_OPERATION_LIFECYCLE_MANAGEMENT -> config.batchOperationLifecycleManagement = value;
      case BATCH_OPERATION_PARTITION_LIFECYCLE -> config.batchOperationPartitionLifecycle = value;
      case BATCH_OPERATION_INITIALIZATION -> config.batchOperationInitialization = value;
      case AD_HOC_SUB_PROCESS_INSTRUCTION -> config.adHocSubProcessInstruction = value;
      case ASYNC_REQUEST -> config.asyncRequest = value;
      case USAGE_METRIC -> config.usageMetrics = value;
      case RUNTIME_INSTRUCTION -> config.runtimeInstruction = value;
      case CLUSTER_VARIABLE -> config.clusterVariable = value;
      case CONDITIONAL_SUBSCRIPTION -> config.conditionalSubscription = value;
      case CONDITIONAL_EVALUATION -> config.conditionalEvaluation = value;
      case GLOBAL_LISTENER_BATCH -> config.globalListenerBatch = value;
      case GLOBAL_LISTENER -> config.globalListener = value;
      case AGENT_INSTANCE -> config.agentInstance = value;
      case AGENT_HISTORY -> config.agentHistory = value;
      case AGENT_DEFINITION -> config.agentDefinition = value;
      default ->
          throw new IllegalArgumentException(
              "No known indexing configuration option for value type " + valueType);
    }
  }

  /**
   * Sets the correct indexing configuration field for the given record type. This is particularly
   * helpful for parameterized tests.
   */
  @SuppressWarnings("checkstyle:innerassignment")
  static void setIndexingForRecordType(
      final IndexConfiguration config, final RecordType recordType, final boolean value) {
    switch (recordType) {
      case EVENT -> config.event = value;
      case COMMAND -> config.command = value;
      case COMMAND_REJECTION -> config.rejection = value;
      default ->
          throw new IllegalArgumentException(
              "No known indexing configuration option for record type " + recordType);
    }
  }

  /**
   * Returns a stream of value types which are export-able by the exporter, i.e. the ones with an
   * index template.
   *
   * <p>Issue https://github.com/camunda/camunda/issues/8337 should fix this and ensure all types
   * have an index template.
   */
  static Stream<ValueType> provideValueTypes() {
    final var excludedValueTypes =
        EnumSet.of(
            ValueType.SBE_UNKNOWN,
            ValueType.NULL_VAL,
            ValueType.PROCESS_INSTANCE_RESULT,
            ValueType.CLOCK,
            ValueType.SCALE,
            // these are not yet supported
            ValueType.AUTHORIZATION,
            ValueType.USER,
            ValueType.ROLE,
            ValueType.TENANT,
            ValueType.GROUP,
            ValueType.MAPPING_RULE,
            ValueType.IDENTITY_SETUP,
            ValueType.RESOURCE,
            ValueType.BATCH_OPERATION_CREATION,
            ValueType.BATCH_OPERATION_CHUNK,
            ValueType.BATCH_OPERATION_EXECUTION,
            ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
            ValueType.BATCH_OPERATION_PARTITION_LIFECYCLE,
            ValueType.BATCH_OPERATION_INITIALIZATION,
            ValueType.USAGE_METRIC,
            ValueType.MULTI_INSTANCE,
            ValueType.HISTORY_DELETION,
            ValueType.CONDITIONAL_SUBSCRIPTION,
            ValueType.CONDITIONAL_EVALUATION,
            ValueType.EXPRESSION,
            ValueType.JOB_METRICS_BATCH,
            ValueType.RESOURCE_REEXPORT,
            ValueType.SECRET_REFERENCE,
            ValueType.BUFFERED_COMMAND,
            ValueType.ELEMENT_INSTANCE_WALK,
            ValueType.PROCESS_DEFINITION_RESTORE,
            ValueType.POLICY_UPDATE,
            ValueType.PROCESS_DEFINITION_SUSPENSION,
            ValueType.CASE,
            ValueType.CASE_STAGE,
            // internal engine-to-engine record, never exported by design
            ValueType.AGENT_HISTORY_BATCH,
            // a read of the engine state that changes nothing, never exported by design
            ValueType.USER_TASK_LOOKUP,
            // no templates yet, they come with the probe export (#68870)
            ValueType.PROBE,
            ValueType.PROBE_BATCH,
            // no template yet, the storage ordinal export comes later
            ValueType.STORAGE_ORDINAL_MANAGEMENT,
            ValueType.STORAGE_ORDINAL_PARTITION,
            // the behavior version commit, exporting it is not part of 8.11
            ValueType.CLUSTER_BEHAVIOR);
    return EnumSet.complementOf(excludedValueTypes).stream();
  }

  static Stream<Arguments> provideValueTypesWithCurrentAndPreviousVersions() {
    return TestSupport.provideValueTypes()
        .flatMap(
            valueType ->
                Stream.of(
                    Arguments.of(valueType, VersionUtil.getVersionLowerCase()),
                    Arguments.of(valueType, VersionUtil.getPreviousVersion().toLowerCase())));
  }
}
