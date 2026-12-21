/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.opensearch;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonParser.Feature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.annotation.JsonAppend;
import io.camunda.zeebe.exporter.opensearch.dto.BulkIndexAction;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.value.ClusterVariableRecordValue;
import io.camunda.zeebe.protocol.record.value.CommandDistributionRecordValue;
import io.camunda.zeebe.protocol.record.value.DecisionEvaluationRecordValue;
import io.camunda.zeebe.protocol.record.value.EvaluatedDecisionValue;
import io.camunda.zeebe.protocol.record.value.JobBatchRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceCreationRecordValue.ProcessInstanceCreationRuntimeInstructionValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.StorageOrdinalRelated;
import io.camunda.zeebe.protocol.record.value.UserTaskRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.protocol.record.value.deployment.ProcessMetadataValue;
import io.camunda.zeebe.protocol.record.value.management.CheckpointRecordValue;
import io.camunda.zeebe.util.SemanticVersion;
import io.camunda.zeebe.util.VersionUtil;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Buffers indexing requests of records. Each bulk operation is serialized before being buffered to
 * avoid having to serialize it again on retry.
 */
final class BulkIndexRequest {

  public static final ObjectMapper MAPPER =
      new ObjectMapper()
          .addMixIn(Record.class, RecordSequenceMixin.class)
          .addMixIn(EvaluatedDecisionValue.class, EvaluatedDecisionMixin.class)
          .addMixIn(CommandDistributionRecordValue.class, CommandDistributionMixin.class)
          .addMixIn(StorageOrdinalRelated.class, StorageOrdinalMixin.class)
          .addMixIn(ProcessInstanceRecordValue.class, ProcessInstanceMixin.class)
          .enable(Feature.ALLOW_SINGLE_QUOTES);

  private static final ObjectMapper PREVIOUS_VERSION_MAPPER =
      new ObjectMapper()
          .addMixIn(Record.class, RecordSequenceMixin.class)
          .addMixIn(CommandDistributionRecordValue.class, CommandDistributionMixin.class)
          .addMixIn(EvaluatedDecisionValue.class, EvaluatedDecisionMixin.class)
          .addMixIn(JobRecordValue.class, JobMixin.class)
          .addMixIn(JobBatchRecordValue.class, JobBatchMixin.class)
          .addMixIn(UserTaskRecordValue.class, UserTaskMixin.class)
          .addMixIn(DecisionEvaluationRecordValue.class, BusinessIdMixin.class)
          .addMixIn(ClusterVariableRecordValue.class, ClusterVariableMixin.class)
          .addMixIn(ProcessInstanceCreationRecordValue.class, ProcessInstanceCreationMixin.class)
          .addMixIn(VariableRecordValue.class, VariableMixin.class)
          .addMixIn(StorageOrdinalRelated.class, StorageOrdinalMixin.class)
          .addMixIn(ProcessInstanceRecordValue.class, ProcessInstanceMixin.class)
          .addMixIn(CheckpointRecordValue.class, CheckpointMixin.class)
          .addMixIn(ProcessMetadataValue.class, ProcessMetadataMixin.class)
          .enable(Feature.ALLOW_SINGLE_QUOTES);

  // The property of the ES record template to store the sequence of the record.
  private static final String RECORD_SEQUENCE_PROPERTY = "sequence";
  private static final String RECORD_AUTHORIZATIONS_PROPERTY = "authorizations";
  private static final String RECORD_AGENT_PROPERTY = "agent";
  private static final String RECORD_REQUEST_CHANNEL_TYPE_PROPERTY = "requestChannelType";
  private static final String RECORD_REQUEST_TOOL_NAME_PROPERTY = "requestToolName";
  private static final String RECORD_INTERNAL_OPERATION_REFERENCE_PROPERTY =
      "internalOperationReference";
  private static final String RECORD_INTERNAL_OPERATION_TYPE_PROPERTY = "internalOperationType";
  private static final String RECORD_DECISION_EVALUATION_INSTANCE_KEY_PROPERTY =
      "decisionEvaluationInstanceKey";
  private static final String AUTH_INFO_PROPERTY = "authInfo";
  private static final String PRIORITY_PROPERTY = "priority";
  private static final String ELEMENT_TYPE_PROPERTY = "elementType";
  private static final String BUSINESS_ID_PROPERTY = "businessId";
  private static final String DISPLAY_NAME_PROPERTY = "displayName";
  private static final String JOB_LEASE_TOKEN_PROPERTY = "jobLeaseToken";
  private static final String SECRET_REFERENCES_PROPERTY = "secretReferences";
  private static final String WITH_LEASE_PROPERTY = "withLease";
  private static final String METADATA_PROPERTY = "metadata";
  private static final String KIND_PROPERTY = "kind";
  private static final String STORAGE_ORDINAL_PROPERTY = "storageOrdinal";
  private static final String RESUME_FROM_JOB_KEY_PROPERTY = "resumeFromJobKey";
  private static final String RESUME_FROM_USER_TASK_KEY_PROPERTY = "resumeFromUserTaskKey";
  private static final String CONTIGUOUS_WITH_BACKUP_POSITION_PROPERTY =
      "contiguousWithBackupPosition";
  private static final String PROCESS_IDS_PROPERTY = "bpmnProcessIds";
  private static final String NUMBER_OF_PARTITIONS_PROPERTY = "numberOfPartitions";
  private static final String PROCESS_NAME_PROPERTY = "processName";
  private static final String CHECKPOINT_TIMESTAMP_PROPERTY = "checkpointTimestamp";
  private static final String SCOPE_BPMN_ELEMENT_TYPE_PROPERTY = "scopeBpmnElementType";
  private final List<IndexOperation> operations = new ArrayList<>();
  private BulkIndexAction lastIndexedMetadata;
  private int memoryUsageBytes = 0;

  /**
   * Queues the given record for indexing as a bulk operation. The records are serialized before
   * being added to the buffer to avoid having to serialize them again on retry. These will be
   * flushed to OpenSearch when flush conditions are met, e.g. when the buffer reaches a certain
   * size or after a certain time has passed.
   *
   * <p>The call is a no-op if the last indexed action is the same as the given one.
   *
   * @param action the bulk action to take
   * @param record the record that will be the source of the document
   * @param recordSequence the sequence number of the record
   * @return true if the record was appended to the batch, false if the record is already indexed in
   *     the batch because only one copy of the record is allowed in the batch
   */
  boolean index(
      final BulkIndexAction action, final Record<?> record, final RecordSequence recordSequence) {
    // exit early in case we're retrying the last indexed record again
    if (lastIndexedMetadata != null && lastIndexedMetadata.equals(action)) {
      return false;
    }

    final byte[] source;
    try {
      source = serializeRecord(record, recordSequence);
    } catch (final IOException e) {
      throw new OpensearchExporterException(
          String.format("Failed to serialize record to JSON for indexing action %s", action), e);
    }

    final IndexOperation command = new IndexOperation(action, source);
    memoryUsageBytes += command.source().length;
    lastIndexedMetadata = action;
    operations.add(command);
    return true;
  }

  private static byte[] serializeRecord(final Record<?> record, final RecordSequence recordSequence)
      throws IOException {
    final var mapper =
        isPreviousVersionRecord(record.getBrokerVersion()) ? PREVIOUS_VERSION_MAPPER : MAPPER;
    return mapper
        .writer()
        // Enhance the serialized record by its sequence number. The sequence number is not a part
        // of the record itself but a special property for Elasticsearch. It can be used to limit
        // the number of records when reading from the index, for example, by using a range query.
        // Read https://github.com/camunda/camunda/issues/10568 for details.
        .withAttribute(RECORD_SEQUENCE_PROPERTY, recordSequence.sequence())
        .writeValueAsBytes(record);
  }

  /** Returns the number of operations indexed so far. */
  int size() {
    return operations.size();
  }

  /** Returns an approximate amount of memory used by this buffer. */
  int memoryUsageBytes() {
    return memoryUsageBytes;
  }

  /** Returns true if no operations were indexed, i.e. {@link #size()} is 0, false otherwise. */
  boolean isEmpty() {
    return operations.isEmpty();
  }

  /** Clears the buffer entirely. */
  void clear() {
    operations.clear();
    memoryUsageBytes = 0;
    lastIndexedMetadata = null;
  }

  /** Returns the last action metadata indexed. May be null. */
  BulkIndexAction lastIndexedMetadata() {
    return lastIndexedMetadata;
  }

  /** Returns the currently indexed operations as an unmodifiable shallow copy. */
  List<IndexOperation> bulkOperations() {
    return Collections.unmodifiableList(operations);
  }

  private static boolean isPreviousVersionRecord(final String brokerVersion) {
    final SemanticVersion semanticVersion =
        SemanticVersion.parse(brokerVersion)
            .orElseThrow(
                () ->
                    new IllegalArgumentException(
                        "Expected to parse valid semantic version, but got [%s]"
                            .formatted(brokerVersion)));
    final int currentMinorVersion =
        VersionUtil.getSemanticVersion()
            .map(SemanticVersion::minor)
            .orElseThrow(
                () -> new IllegalStateException("Expected to have a valid semantic version"));
    return semanticVersion.minor() < currentMinorVersion;
  }

  record IndexOperation(BulkIndexAction metadata, byte[] source) {}

  @JsonAppend(attrs = {@JsonAppend.Attr(value = RECORD_SEQUENCE_PROPERTY)})
  @JsonIgnoreProperties({
    RECORD_AUTHORIZATIONS_PROPERTY,
    RECORD_AGENT_PROPERTY,
    RECORD_REQUEST_CHANNEL_TYPE_PROPERTY,
    RECORD_REQUEST_TOOL_NAME_PROPERTY,
    RECORD_INTERNAL_OPERATION_REFERENCE_PROPERTY,
    RECORD_INTERNAL_OPERATION_TYPE_PROPERTY
  })
  private static final class RecordSequenceMixin {}

  @JsonIgnoreProperties({RECORD_DECISION_EVALUATION_INSTANCE_KEY_PROPERTY})
  private static final class EvaluatedDecisionMixin {}

  @JsonIgnoreProperties({AUTH_INFO_PROPERTY})
  private static final class CommandDistributionMixin {}

  @JsonIgnoreProperties({
    PRIORITY_PROPERTY,
    ELEMENT_TYPE_PROPERTY,
    BUSINESS_ID_PROPERTY,
    JOB_LEASE_TOKEN_PROPERTY,
    SECRET_REFERENCES_PROPERTY,
    STORAGE_ORDINAL_PROPERTY
  })
  private static final class JobMixin {}

  @JsonIgnoreProperties({WITH_LEASE_PROPERTY})
  private static final class JobBatchMixin {}

  /**
   * Shared by record values that need to strip {@code businessId} and {@code storageOrdinal} for
   * previous versions.
   */
  @JsonIgnoreProperties({BUSINESS_ID_PROPERTY, STORAGE_ORDINAL_PROPERTY})
  private static final class BusinessIdMixin {}

  /**
   * Strips the properties that the strict index of the previous version does not declare yet.
   *
   * <p>{@code displayName} was added to the user task record template in 8.11, so the strict index
   * of the previous version does not declare it.
   */
  @JsonIgnoreProperties({BUSINESS_ID_PROPERTY, STORAGE_ORDINAL_PROPERTY, DISPLAY_NAME_PROPERTY})
  private static final class UserTaskMixin {}

  @JsonIgnoreProperties({METADATA_PROPERTY, KIND_PROPERTY, SECRET_REFERENCES_PROPERTY})
  private static final class ClusterVariableMixin {}

  /**
   * Strips {@code processName}, added to the creation record template in 8.11, which the strict
   * index of the previous version does not declare. This class-level ignoral shadows {@link
   * StorageOrdinalMixin}, so it must also repeat the {@code storageOrdinal} ignoral.
   *
   * <p>The runtime-instruction ignoral is applied on the property rather than on the runtime
   * instruction type: the instruction implementation declares its own
   * {@code @JsonIgnoreProperties}, which would shadow a mix-in on its value interface.
   */
  @JsonIgnoreProperties({STORAGE_ORDINAL_PROPERTY, PROCESS_NAME_PROPERTY})
  private abstract static class ProcessInstanceCreationMixin {
    @JsonIgnoreProperties({PROCESS_IDS_PROPERTY})
    abstract List<ProcessInstanceCreationRuntimeInstructionValue> getRuntimeInstructions();
  }

  /**
   * Strips the properties that the strict index of the previous version does not declare yet.
   *
   * <p>{@code scopeBpmnElementType} was added to the variable record template in this version. A
   * record written by the previous version still serializes it with its default value, so it must
   * be stripped. This mix-in shadows {@link StorageOrdinalMixin}, so it repeats its ignoral.
   */
  @JsonIgnoreProperties({STORAGE_ORDINAL_PROPERTY, SCOPE_BPMN_ELEMENT_TYPE_PROPERTY})
  private static final class VariableMixin {}

  /**
   * The storage ordinal is only used to route a record's document to its storage location; it must
   * not be stored in the document itself.
   */
  @JsonIgnoreProperties({STORAGE_ORDINAL_PROPERTY})
  private static final class StorageOrdinalMixin {}

  /**
   * The resume-from cursors are transient values carried on RESUME_JOBS and RESUME_USER_TASKS
   * commands to drive the resume; they must not be stored in the exported document. This mix-in is
   * the most specific one for a process-instance value, so it shadows {@link StorageOrdinalMixin}
   * and must also repeat the {@code storageOrdinal} ignoral it would otherwise inherit.
   */
  @JsonIgnoreProperties({
    STORAGE_ORDINAL_PROPERTY,
    RESUME_FROM_JOB_KEY_PROPERTY,
    RESUME_FROM_USER_TASK_KEY_PROPERTY
  })
  private static final class ProcessInstanceMixin {}

  /**
   * Strips the checkpoint properties added in 8.11: the strict checkpoint index of the previous
   * version does not declare them, and updating the template does not update existing indices.
   */
  @JsonIgnoreProperties({
    CONTIGUOUS_WITH_BACKUP_POSITION_PROPERTY,
    NUMBER_OF_PARTITIONS_PROPERTY,
    CHECKPOINT_TIMESTAMP_PROPERTY
  })
  private static final class CheckpointMixin {}

  @JsonIgnoreProperties({PROCESS_NAME_PROPERTY})
  private static final class ProcessMetadataMixin {}
}
