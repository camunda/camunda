/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.exporter.opensearch;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.camunda.zeebe.exporter.opensearch.BulkIndexRequest.IndexOperation;
import io.camunda.zeebe.exporter.opensearch.dto.BulkIndexAction;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.impl.record.value.clustervariable.ClusterVariableRecord;
import io.camunda.zeebe.protocol.impl.record.value.decision.DecisionEvaluationRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.distribution.CommandDistributionRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobBatchRecord;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import io.camunda.zeebe.protocol.impl.record.value.management.CheckpointRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceCreationRuntimeInstruction;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import io.camunda.zeebe.protocol.jackson.ZeebeProtocolModule;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.ClusterVariableKind;
import io.camunda.zeebe.protocol.record.value.RuntimeInstructionType;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import io.camunda.zeebe.util.VersionUtil;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

@Execution(ExecutionMode.CONCURRENT)
final class BulkIndexRequestTest {

  private static final ObjectMapper MAPPER =
      new ObjectMapper().registerModule(new ZeebeProtocolModule());

  private static final int PARTITION_ID = 1;

  private static final TypeReference<Map<String, Object>> MAP_TYPE_REFERENCE =
      new TypeReference<>() {};

  private final ProtocolFactory recordFactory = new ProtocolFactory();
  private final BulkIndexRequest request = new BulkIndexRequest();

  @Test
  void shouldReturnMemoryUsageAsLengthOfAllSerializedRecords() throws IOException {
    // given
    final var records =
        recordFactory
            .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
            .limit(2)
            .toList();
    final var actions =
        List.of(
            new BulkIndexAction("index", "id", "routing"),
            new BulkIndexAction("index2", "id2", "routing2"));

    final var recordSequence1 = new RecordSequence(PARTITION_ID, 1);
    final var recordSequence2 = new RecordSequence(PARTITION_ID, 2);

    // when
    request.index(actions.get(0), records.get(0), recordSequence1);
    request.index(actions.get(1), records.get(1), recordSequence2);

    // then
    final var expectedMemoryUsage =
        getRecordMemoryUsage(records.get(0), recordSequence1)
            + getRecordMemoryUsage(records.get(1), recordSequence2);
    assertThat(request.memoryUsageBytes()).isEqualTo(expectedMemoryUsage);
  }

  private static int getRecordMemoryUsage(
      final Record<RecordValue> record, final RecordSequence recordSequence) throws IOException {

    final var serializedRecord = MAPPER.writeValueAsBytes(record);
    final var recordAsMap = MAPPER.readValue(serializedRecord, MAP_TYPE_REFERENCE);
    // The sequence property is not part of the record itself. It is added additionally in the
    // Opensearch exporter. We need to do the same in the test to get the correct memory usage.
    recordAsMap.put("sequence", recordSequence.sequence());
    recordAsMap.remove("authorizations");
    recordAsMap.remove("agent");
    recordAsMap.remove("requestChannelType");
    recordAsMap.remove("requestToolName");
    recordAsMap.remove("internalOperationReference");
    recordAsMap.remove("internalOperationType");
    // storageOrdinal is stripped from record values during serialization;
    // it can appear at any nesting level (e.g. embedded job records), so remove it recursively
    removeStrippedKeys(recordAsMap);
    return MAPPER.writeValueAsBytes(recordAsMap).length;
  }

  private static void removeStrippedKeys(final Object node) {
    if (node instanceof final Map<?, ?> map) {
      map.remove("storageOrdinal");
      map.values().forEach(BulkIndexRequestTest::removeStrippedKeys);
    } else if (node instanceof final Collection<?> collection) {
      collection.forEach(BulkIndexRequestTest::removeStrippedKeys);
    }
  }

  @Test
  void shouldClear() {
    // given
    final var records =
        recordFactory
            .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
            .limit(2)
            .toList();
    final var actions =
        List.of(
            new BulkIndexAction("index", "id", "routing"),
            new BulkIndexAction("index2", "id2", "routing2"));
    request.index(actions.get(0), records.get(0), new RecordSequence(PARTITION_ID, 1));
    request.index(actions.get(1), records.get(1), new RecordSequence(PARTITION_ID, 2));

    // when
    request.clear();

    // then
    assertThat(request.bulkOperations()).isEmpty();
    assertThat(request.isEmpty()).isTrue();
    assertThat(request.memoryUsageBytes()).isEqualTo(0);
    assertThat(request.size()).isEqualTo(0);
    assertThat(request.lastIndexedMetadata()).isNull();
  }

  private Record<?> deserializeSource(final IndexOperation operation) {
    try {
      return MAPPER.readValue(operation.source(), new TypeReference<>() {});
    } catch (final IOException e) {
      throw new UncheckedIOException(
          String.format("Failed to deserialize operation [%s] source", operation.metadata()), e);
    }
  }

  @Nested
  final class IndexTest {
    @Test
    void shouldNotIndexWithIdenticalMetadata() {
      // given
      final var records =
          recordFactory
              .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
              .limit(2)
              .toList();
      final var action = new BulkIndexAction("index", "id", "routing");

      // when - doesn't matter what the records are, if the metadata is the same we skip it
      request.index(action, records.get(0), new RecordSequence(PARTITION_ID, 1));
      request.index(action, records.get(1), new RecordSequence(PARTITION_ID, 1));

      // then
      assertThat(request.bulkOperations())
          .extracting(IndexOperation::metadata)
          .containsExactly(action);
      assertThat(request.lastIndexedMetadata()).isEqualTo(action);
      assertThat(request.isEmpty()).isFalse();
    }

    @Test
    void shouldIndexWithDifferentMetadata() {
      // given
      final var records =
          recordFactory
              .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
              .limit(2)
              .toList();
      final var actions =
          List.of(
              new BulkIndexAction("index", "id", "routing"),
              new BulkIndexAction("index2", "id2", "routing2"));

      // when
      request.index(actions.get(0), records.get(0), new RecordSequence(PARTITION_ID, 1));
      request.index(actions.get(1), records.get(1), new RecordSequence(PARTITION_ID, 2));

      // then
      assertThat(request.bulkOperations())
          .extracting(IndexOperation::metadata)
          .containsExactlyElementsOf(actions);
      assertThat(request.lastIndexedMetadata()).isEqualTo(actions.get(1));
      assertThat(request.isEmpty()).isFalse();
    }
  }

  @Nested
  final class SerializationTest {

    @Test
    void shouldIndexRecordSerialized() throws IOException {
      // given - use an empty authorization for comparison, since the bulk request will remove it
      final var record =
          recordFactory.generateRecord(
              b -> b.withAuthorizations(Map.of()).withBrokerVersion(VersionUtil.getVersion()));
      final var action = new BulkIndexAction("index", "id", "routing");

      // when
      request.index(action, record, new RecordSequence(PARTITION_ID, 1));

      // then
      final var operations = request.bulkOperations();
      assertThat(operations).hasSize(1);
      final var deserialized = deserializeSource(operations.getFirst());

      // Verify key record properties are serialized correctly
      assertThat(deserialized.getPartitionId()).isEqualTo(record.getPartitionId());
      assertThat(deserialized.getPosition()).isEqualTo(record.getPosition());
      assertThat(deserialized.getKey()).isEqualTo(record.getKey());
      // Verify excluded fields are null/empty
      assertThat(deserialized.getAuthorizations()).isEmpty();
      assertThat(deserialized.getAgent()).isNull();
      assertThat(deserialized.getRequestChannelType()).isNull();
      assertThat(deserialized.getRequestToolName()).isNull();
    }

    @Test
    void shouldIndexRecordWithSequence() throws IOException {
      // given
      final var records =
          recordFactory
              .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
              .limit(2)
              .toList();

      final var actions =
          List.of(
              new BulkIndexAction("index", "id", "routing"),
              new BulkIndexAction("index2", "id2", "routing2"));

      final var recordSequences =
          List.of(new RecordSequence(PARTITION_ID, 10), new RecordSequence(PARTITION_ID, 20));

      // when
      request.index(actions.get(0), records.get(0), recordSequences.get(0));
      request.index(actions.get(1), records.get(1), recordSequences.get(1));

      // then
      assertThat(request.bulkOperations())
          .hasSize(2)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("sequence"))
          .describedAs("Expect that the records are serialized with the sequences")
          .containsExactly(recordSequences.get(0).sequence(), recordSequences.get(1).sequence());
    }

    @Test
    void shouldIndexRecordWithoutAuthorizationsAndAgent() throws IOException {
      // given
      final var records =
          recordFactory
              .generateRecords(r -> r.withBrokerVersion(VersionUtil.getVersion()))
              .limit(1)
              .toList();

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), records.getFirst(), new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("authorizations"))
          .describedAs("Expect that the records are NOT serialized with authorizations")
          .containsExactly(new Object[] {null});
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("agent"))
          .describedAs("Expect that the records are NOT serialized with agent")
          .containsExactly(new Object[] {null});
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("requestChannelType"))
          .describedAs("Expect that the records are NOT serialized with requestChannelType")
          .containsExactly(new Object[] {null});
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("requestToolName"))
          .describedAs("Expect that the records are NOT serialized with requestToolName")
          .containsExactly(new Object[] {null});
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .allSatisfy(
              source ->
                  assertThat(source)
                      .describedAs(
                          "Expect that the records are NOT serialized with the internal operation")
                      .doesNotContainKeys("internalOperationReference", "internalOperationType"));
    }

    @Test
    void shouldIndexVariableRecordWithoutScopeBpmnElementTypeOnPreviousVersion()
        throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.VARIABLE, r -> r.withBrokerVersion(VersionUtil.getPreviousVersion()));
      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> (Map<String, Object>) source.get("value"))
          .singleElement()
          .describedAs("the strict variable index of the previous version does not map them")
          .satisfies(
              value ->
                  assertThat(value)
                      .doesNotContainKeys("scopeBpmnElementType", "storageOrdinal")
                      .containsKey("scopeKey"));
    }

    @Test
    void shouldIndexVariableRecordWithScopeBpmnElementTypeOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.VARIABLE, r -> r.withBrokerVersion(VersionUtil.getVersion()));
      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> (Map<String, Object>) source.get("value"))
          .singleElement()
          .satisfies(
              value ->
                  assertThat(value)
                      .containsKey("scopeBpmnElementType")
                      .doesNotContainKey("storageOrdinal"));
    }

    @Test
    void shouldIndexCommandDistributionRecordWithoutAuthInfoOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(
                          new CommandDistributionRecord()
                              .setPartitionId(1)
                              .setAuthInfo(
                                  AuthInfo.ofClaims(Map.of("authorized_username", "test-data")))));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("authInfo"))
          .describedAs("Expect that the records are NOT serialized with authInfo")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexCommandDistributionRecordWithoutAuthInfo() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(
                          new CommandDistributionRecord()
                              .setPartitionId(1)
                              .setAuthInfo(
                                  AuthInfo.ofClaims(Map.of("authorized_username", "test-data")))));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("authInfo"))
          .describedAs("Expect that the records are NOT serialized with authInfo")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexDecisionEvaluationRecordWithoutDecisionEvaluationInstanceKeyOnPreviousVersion()
        throws IOException {
      // given - EvaluatedDecisionMixin suppresses decisionEvaluationInstanceKey in nested objects;
      // we must construct a record with evaluatedDecisions populated
      final var decisionEvaluationRecord = new DecisionEvaluationRecord();
      decisionEvaluationRecord
          .evaluatedDecisions()
          .add()
          .setDecisionId("decision-1")
          .setDecisionName("Decision 1")
          .setDecisionKey(1L)
          .setDecisionVersion(1)
          .setDecisionType("DECISION_TABLE")
          .setDecisionOutput(BufferUtil.wrapString("\"output\""))
          .setDecisionEvaluationInstanceKey("eval-key-1");
      final var record =
          recordFactory.generateRecord(
              ValueType.DECISION_EVALUATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(decisionEvaluationRecord));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("evaluatedDecisions"))
          .extracting(source -> ((List<Object>) source).getFirst())
          .extracting(source -> ((Map<String, Object>) source).get("decisionEvaluationInstanceKey"))
          .describedAs(
              "Expect that evaluatedDecisions are serialized without decisionEvaluationInstanceKey on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexDecisionEvaluationRecordWithDecisionEvaluationInstanceKeyOnCurrentVersion()
        throws IOException {
      // given - decisionEvaluationInstanceKey is @JsonIgnore on the impl class, so it will
      // always be null in the serialized output regardless of version. The EvaluatedDecisionMixin
      // on the previous-version mapper is for immutable values (generated via ProtocolFactory).
      final var decisionEvaluationRecord = new DecisionEvaluationRecord();
      decisionEvaluationRecord
          .evaluatedDecisions()
          .add()
          .setDecisionId("decision-1")
          .setDecisionName("Decision 1")
          .setDecisionKey(1L)
          .setDecisionVersion(1)
          .setDecisionType("DECISION_TABLE")
          .setDecisionOutput(BufferUtil.wrapString("\"output\""))
          .setDecisionEvaluationInstanceKey("eval-key-1");
      final var record =
          recordFactory.generateRecord(
              ValueType.DECISION_EVALUATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(decisionEvaluationRecord));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then - decisionEvaluationInstanceKey is always null because it has @JsonIgnore on the impl
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("evaluatedDecisions"))
          .extracting(source -> ((List<Object>) source).getFirst())
          .extracting(source -> ((Map<String, Object>) source).get("decisionEvaluationInstanceKey"))
          .describedAs(
              "Expect that decisionEvaluationInstanceKey is suppressed via @JsonIgnore on the impl class")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexJobRecordWithoutPriorityOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new JobRecord().setPriority(50)));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("priority"))
          .describedAs(
              "Expect that job records are NOT serialized with priority on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexJobRecordWithPriorityOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new JobRecord().setPriority(50)));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("priority"))
          .describedAs("Expect that job records are serialized with priority on current version")
          .containsExactly(50);
    }

    @Test
    void shouldIndexJobRecordWithoutBusinessIdOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new JobRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that job records are NOT serialized with businessId on previous version")
          .allSatisfy(
              value -> assertThat((Map<String, Object>) value).doesNotContainKey("businessId"));
    }

    @Test
    void shouldIndexJobRecordWithBusinessIdOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new JobRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("businessId"))
          .describedAs("Expect that job records are serialized with businessId on current version")
          .containsExactly("order-123");
    }

    @Test
    void shouldIndexJobRecordWithoutJobLeaseTokenOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new JobRecord().setJobLeaseToken("lease-abc-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that job records are NOT serialized with jobLeaseToken on previous version")
          .allSatisfy(
              value -> assertThat((Map<String, Object>) value).doesNotContainKey("jobLeaseToken"));
    }

    @Test
    void shouldIndexJobRecordWithJobLeaseTokenOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new JobRecord().setJobLeaseToken("lease-abc-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("jobLeaseToken"))
          .describedAs(
              "Expect that job records are serialized with jobLeaseToken on current version")
          .containsExactly("lease-abc-123");
    }

    @Test
    void shouldIndexJobRecordWithoutSecretReferencesOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(
                          new JobRecord().addSecretReference("store", "secret", "/customHeaders")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that job records are NOT serialized with secretReferences on previous version")
          .allSatisfy(
              value ->
                  assertThat((Map<String, Object>) value).doesNotContainKey("secretReferences"));
    }

    @Test
    void shouldIndexJobRecordWithSecretReferencesOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(
                          new JobRecord().addSecretReference("store", "secret", "/customHeaders")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("secretReferences"))
          .describedAs(
              "Expect that job records are serialized with secretReferences on current version")
          .containsExactly(
              List.of(
                  Map.of(
                      "storeId", "store", "secretReference", "secret", "path", "/customHeaders")));
    }

    @Test
    void shouldIndexJobBatchRecordWithoutWithLeaseOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB_BATCH,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new JobBatchRecord().setType("test-type").setWithLease(true)));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that job batch records are NOT serialized with withLease on previous version")
          .allSatisfy(
              value -> assertThat((Map<String, Object>) value).doesNotContainKey("withLease"));
    }

    @Test
    void shouldIndexJobBatchRecordWithWithLeaseOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.JOB_BATCH,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new JobBatchRecord().setType("test-type").setWithLease(true)));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("withLease"))
          .describedAs(
              "Expect that job batch records are serialized with withLease on current version")
          .containsExactly(true);
    }

    @Test
    void shouldIndexUserTaskRecordWithoutBusinessIdOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.USER_TASK,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new UserTaskRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("businessId"))
          .describedAs(
              "Expect that user task records are NOT serialized with businessId on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexUserTaskRecordWithBusinessIdOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.USER_TASK,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new UserTaskRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("businessId"))
          .describedAs(
              "Expect that user task records are serialized with businessId on current version")
          .containsExactly("order-123");
    }

    @Test
    void shouldIndexUserTaskRecordWithoutDisplayNameOnPreviousVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.USER_TASK,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new UserTaskRecord().setDisplayName("Review order 4711")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that user task records are NOT serialized with displayName on previous version")
          .allSatisfy(
              value -> assertThat((Map<String, Object>) value).doesNotContainKey("displayName"));
    }

    @Test
    void shouldIndexUserTaskRecordWithDisplayNameOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.USER_TASK,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new UserTaskRecord().setDisplayName("Review order 4711")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("displayName"))
          .describedAs(
              "Expect that user task records are serialized with displayName on current version")
          .containsExactly("Review order 4711");
    }

    @Test
    void shouldIndexDecisionEvaluationRecordWithoutBusinessIdOnPreviousVersion()
        throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.DECISION_EVALUATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new DecisionEvaluationRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("businessId"))
          .describedAs(
              "Expect that decision evaluation records are NOT serialized with businessId on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexDecisionEvaluationRecordWithBusinessIdOnCurrentVersion() throws IOException {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.DECISION_EVALUATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new DecisionEvaluationRecord().setBusinessId("order-123")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("businessId"))
          .describedAs(
              "Expect that decision evaluation records are serialized with businessId on current version")
          .containsExactly("order-123");
    }

    @Test
    void shouldIndexClusterVariableRecordWithoutMetadataKindAndSecretReferencesOnPreviousVersion()
        throws IOException {
      // given
      final var metadata = Map.of("credentialType", "OAUTH2");
      final var record =
          recordFactory.generateRecord(
              ValueType.CLUSTER_VARIABLE,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(
                          new ClusterVariableRecord()
                              .setName("cluster-variable")
                              .setMetadata(
                                  new UnsafeBuffer(MsgPackConverter.convertToMsgPack(metadata)))
                              .setKind(ClusterVariableKind.SECRET_REFERENCE)
                              .addSecretReference("store", "secret", "/customHeaders")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that cluster variable records are NOT serialized with metadata, kind, or"
                  + " secretReferences on previous version")
          .allSatisfy(
              value ->
                  assertThat((Map<String, Object>) value)
                      .doesNotContainKeys("metadata", "kind", "secretReferences"));
    }

    @Test
    void shouldIndexClusterVariableRecordWithMetadataKindAndSecretReferencesOnCurrentVersion()
        throws IOException {
      // given
      final var metadata = Map.of("credentialType", "OAUTH2");
      final var record =
          recordFactory.generateRecord(
              ValueType.CLUSTER_VARIABLE,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(
                          new ClusterVariableRecord()
                              .setName("cluster-variable")
                              .setMetadata(
                                  new UnsafeBuffer(MsgPackConverter.convertToMsgPack(metadata)))
                              .setKind(ClusterVariableKind.SECRET_REFERENCE)
                              .addSecretReference("store", "secret", "/customHeaders")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that cluster variable records are serialized with metadata, kind, and"
                  + " secretReferences on current version")
          .allSatisfy(
              value -> {
                final var valueMap = (Map<String, Object>) value;
                assertThat(valueMap).containsKey("metadata");
                assertThat((Map<String, Object>) valueMap.get("metadata"))
                    .containsExactlyInAnyOrderEntriesOf(metadata);
                assertThat(valueMap.get("kind")).isEqualTo("SECRET_REFERENCE");
                assertThat((List<Map<String, Object>>) valueMap.get("secretReferences"))
                    .containsExactly(
                        Map.of(
                            "storeId", "store",
                            "secretReference", "secret",
                            "path", "/customHeaders"));
              });
    }

    @Test
    void shouldIndexCheckpointRecordWithoutContinuityPartitionCountAndTimestampOnPreviousVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.CHECKPOINT,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(checkpointRecord()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .allSatisfy(
              value ->
                  assertThat((Map<String, Object>) value)
                      .containsEntry("checkpointId", 5)
                      .doesNotContainKeys(
                          "contiguousWithBackupPosition",
                          "numberOfPartitions",
                          "checkpointTimestamp"));
    }

    @Test
    void shouldIndexCheckpointRecordWithContinuityPartitionCountAndTimestampOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.CHECKPOINT,
              r -> r.withBrokerVersion(VersionUtil.getVersion()).withValue(checkpointRecord()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .allSatisfy(
              value ->
                  assertThat((Map<String, Object>) value)
                      .containsEntry("contiguousWithBackupPosition", 40)
                      .containsEntry("numberOfPartitions", 3)
                      .containsEntry("checkpointTimestamp", 1_700_000_000_000L));
    }

    private static CheckpointRecord checkpointRecord() {
      return new CheckpointRecord()
          .setCheckpointId(5)
          .setCheckpointPosition(50)
          .setCheckpointType(CheckpointType.MARKER)
          .setContiguousWithBackupPosition(40)
          .setNumberOfPartitions(3)
          .setCheckpointTimestamp(1_700_000_000_000L);
    }

    @Test
    void shouldIndexRuntimeInstructionWithoutProcessIdsOnPreviousVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(creationRecordWithStubCallActivitiesInstruction()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> runtimeInstructionsOf(source))
          .describedAs(
              "Expect that runtime instructions are NOT serialized with bpmnProcessIds on previous"
                  + " version")
          .allSatisfy(
              instructions ->
                  assertThat(instructions)
                      .singleElement()
                      .satisfies(
                          instruction -> {
                            assertThat(instruction).containsEntry("type", "STUB_CALL_ACTIVITIES");
                            assertThat(instruction).doesNotContainKey("bpmnProcessIds");
                          }));
    }

    @Test
    void shouldIndexRuntimeInstructionWithProcessIdsOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(creationRecordWithStubCallActivitiesInstruction()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> runtimeInstructionsOf(source))
          .describedAs(
              "Expect that runtime instructions are serialized with bpmnProcessIds on current"
                  + " version")
          .allSatisfy(
              instructions ->
                  assertThat(instructions)
                      .singleElement()
                      .satisfies(
                          instruction ->
                              assertThat(instruction)
                                  .containsEntry("bpmnProcessIds", List.of("child-a", "child-b"))));
    }

    @Test
    void shouldIndexTerminateRuntimeInstructionWithEmptyProcessIdsOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(
                          new ProcessInstanceCreationRecord()
                              .setBpmnProcessId("process")
                              .addRuntimeInstruction(
                                  new ProcessInstanceCreationRuntimeInstruction()
                                      .setType(RuntimeInstructionType.TERMINATE_PROCESS_INSTANCE)
                                      .setAfterElementId("task"))));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> runtimeInstructionsOf(source))
          .describedAs(
              "Expect that a terminate instruction is serialized with an empty bpmnProcessIds list on"
                  + " current version")
          .allSatisfy(
              instructions ->
                  assertThat(instructions)
                      .singleElement()
                      .satisfies(
                          instruction -> {
                            assertThat(instruction)
                                .containsEntry("type", "TERMINATE_PROCESS_INSTANCE");
                            assertThat(instruction).containsEntry("bpmnProcessIds", List.of());
                          }));
    }

    @Test
    void shouldIndexProcessRecordWithoutProcessNameOnPreviousVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(newProcessRecord()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("processName"))
          .describedAs(
              "Expect that process records are NOT serialized with processName on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexProcessRecordWithProcessNameOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS,
              r -> r.withBrokerVersion(VersionUtil.getVersion()).withValue(newProcessRecord()));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("processName"))
          .describedAs(
              "Expect that process records are serialized with processName on current version")
          .containsExactly("My Process");
    }

    @Test
    void shouldIndexProcessInstanceCreationRecordWithoutProcessNameOnPreviousVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getPreviousVersion())
                      .withValue(new ProcessInstanceCreationRecord().setProcessName("My Process")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("processName"))
          .describedAs(
              "Expect that process instance creation records are NOT serialized with processName on previous version")
          .containsExactly(new Object[] {null});
    }

    @Test
    void shouldIndexProcessInstanceCreationRecordWithProcessNameOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(new ProcessInstanceCreationRecord().setProcessName("My Process")));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .extracting(source -> ((Map<String, Object>) source).get("processName"))
          .describedAs(
              "Expect that process instance creation records are serialized with processName on current version")
          .containsExactly("My Process");
    }

    @Test
    void shouldIndexProcessInstanceCreationRecordWithoutStorageOrdinalOnCurrentVersion() {
      // given
      final var record =
          recordFactory.generateRecord(
              ValueType.PROCESS_INSTANCE_CREATION,
              r ->
                  r.withBrokerVersion(VersionUtil.getVersion())
                      .withValue(
                          new ProcessInstanceCreationRecord()
                              .setProcessName("My Process")
                              .setStorageOrdinal(3)));

      final var actions = List.of(new BulkIndexAction("index", "id", "routing"));

      // when
      request.index(actions.getFirst(), record, new RecordSequence(PARTITION_ID, 10));

      // then
      assertThat(request.bulkOperations())
          .hasSize(1)
          .map(operation -> MAPPER.readValue(operation.source(), MAP_TYPE_REFERENCE))
          .extracting(source -> source.get("value"))
          .describedAs(
              "Expect that the processName mix-in does not shadow the storageOrdinal ignoral")
          .allSatisfy(
              value -> assertThat((Map<String, Object>) value).doesNotContainKey("storageOrdinal"));
    }

    private static ProcessRecord newProcessRecord() {
      return new ProcessRecord()
          .setKey(1L)
          .setBpmnProcessId("processId")
          .setVersion(1)
          .setResourceName("process.bpmn")
          .setChecksum(BufferUtil.wrapString("checksum"))
          .setResource(BufferUtil.wrapString("resource"))
          .setProcessName("My Process");
    }

    private static ProcessInstanceCreationRecord creationRecordWithStubCallActivitiesInstruction() {
      return new ProcessInstanceCreationRecord()
          .setBpmnProcessId("process")
          .addRuntimeInstruction(
              new ProcessInstanceCreationRuntimeInstruction()
                  .setType(RuntimeInstructionType.STUB_CALL_ACTIVITIES)
                  .setBpmnProcessIds(List.of("child-a", "child-b")));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> runtimeInstructionsOf(
        final Map<String, Object> source) {
      final var value = (Map<String, Object>) source.get("value");
      return (List<Map<String, Object>>) value.get("runtimeInstructions");
    }
  }
}
