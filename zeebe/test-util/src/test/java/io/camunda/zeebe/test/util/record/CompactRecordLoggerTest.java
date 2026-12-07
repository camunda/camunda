/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.test.util.record;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.value.AgentDefinitionType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryContentType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRole;
import io.camunda.zeebe.protocol.record.value.AgentInstanceStatus;
import io.camunda.zeebe.protocol.record.value.CaseLifecycleState;
import io.camunda.zeebe.protocol.record.value.CaseStageState;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentDefinitionRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryEmbeddedToolCallValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryMessageContentValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryMetricsValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentInstanceDefinitionValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableCaseStageRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableClusterBehaviorRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableDocumentReferenceMetadataValue;
import io.camunda.zeebe.protocol.record.value.ImmutableDocumentReferenceValue;
import io.camunda.zeebe.protocol.record.value.ImmutableElementInstanceWalkRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableEncodedClusterBehaviorValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessDefinitionSuspensionRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessDefinitionSuspensionResolvedVersionValue;
import io.camunda.zeebe.protocol.record.value.ImmutableProcessInstanceRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableUsageMetricRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableUserTaskLookupRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessDefinitionSuspensionOutcome;
import io.camunda.zeebe.protocol.record.value.UsageMetricRecordValue.EventType;
import io.camunda.zeebe.protocol.record.value.UsageMetricRecordValue.IntervalType;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

class CompactRecordLoggerTest {

  private CompactRecordLogger compactRecordLogger;

  @BeforeEach
  public void beforeEach() {
    compactRecordLogger = new CompactRecordLogger(List.of());
  }

  @ParameterizedTest(name = "has compact logging for {0}")
  @EnumSource(ValueType.class)
  public void shouldHaveCompactLoggerForValueType(final ValueType valueType) {
    assertThat(compactRecordLogger.getSupportedValueTypes())
        .as(
            """
            Expected CompactRecordLogger to support logging for value type '%s'.
            If you're introducing a new record, make sure to add a compact logger for it.
            """,
            valueType)
        .contains(valueType);
  }

  /**
   * Tests the summarization logic for records via the `summarizeXyz(...)` methods in {@link
   * CompactRecordLogger}.
   */
  @Nested
  class CompactSummaryTest {

    @Test
    void shouldSummarizeElementInstanceWalkRecord() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.ELEMENT_INSTANCE_WALK)
              .withValue(
                  ImmutableElementInstanceWalkRecordValue.builder()
                      .withProcessInstanceKey(123L)
                      .withProcessDefinitionKey(234L)
                      .withElementInstanceKey(456L)
                      .withParentKey(345L)
                      .withIndex(567L)
                      .withStorageOrdinal(1001)
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeElementInstanceWalk(record);

      // then
      assertThat(summary).isEqualTo("PI:K123 EI:K456 parent:K345 idx:K567");
    }

    @Test
    void shouldSummarizeClusterBehaviorRecord() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.CLUSTER_BEHAVIOR)
              .withValue(
                  ImmutableClusterBehaviorRecordValue.builder()
                      .withClusterBehavior(
                          ImmutableEncodedClusterBehaviorValue.builder()
                              .withFirstUnsupportedCapability(3)
                              .withCapabilityBitmask(List.of(23L, 64L))
                              .withBehaviorVersion("8.11.0")
                              .build())
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeClusterBehavior(record);

      // then
      assertThat(summary).isEqualTo("version:8.11.0 firstUnsupported:3");
    }

    @Test
    void shouldSummarizeClusterBehaviorRecordWithUnknownVersion() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.CLUSTER_BEHAVIOR)
              .withValue(
                  ImmutableClusterBehaviorRecordValue.builder()
                      .withClusterBehavior(
                          ImmutableEncodedClusterBehaviorValue.builder()
                              .withFirstUnsupportedCapability(0)
                              .withCapabilityBitmask(List.of())
                              .withBehaviorVersion("")
                              .build())
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeClusterBehavior(record);

      // then
      assertThat(summary).isEqualTo("version:unknown firstUnsupported:0");
    }

    @Test
    void shouldSummarizeProcessDefinitionSuspensionByKey() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
              .withValue(
                  ImmutableProcessDefinitionSuspensionRecordValue.builder()
                      .withProcessDefinitionKey(123L)
                      .withIncludeProcessInstances(true)
                      .withResolvedVersions(
                          List.of(
                              ImmutableProcessDefinitionSuspensionResolvedVersionValue.builder()
                                  .withProcessDefinitionKey(123L)
                                  .withVersion(1)
                                  .withOutcome(ProcessDefinitionSuspensionOutcome.SUSPENDED)
                                  .build()))
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeProcessDefinitionSuspension(record);

      // then
      assertThat(summary).isEqualTo("pdKey:K123 includeProcessInstances resolved:1");
    }

    @Test
    void shouldSummarizeProcessDefinitionSuspensionByBpmnProcessId() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.PROCESS_DEFINITION_SUSPENSION)
              .withValue(
                  ImmutableProcessDefinitionSuspensionRecordValue.builder()
                      .withBpmnProcessId("order")
                      .withVersion(2)
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeProcessDefinitionSuspension(record);

      // then
      assertThat(summary).isEqualTo("\"order\" v2 resolved:0");
    }

    @Test
    void shouldSummarizeUserTaskLookupRecord() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.USER_TASK_LOOKUP)
              .withValue(
                  ImmutableUserTaskLookupRecordValue.builder()
                      .withFetchVariables(List.of("foo", "bar"))
                      .withTenantId("tenant-1")
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeUserTaskLookup(record);

      // then
      assertThat(summary).isEqualTo("fetchVariables:[foo, bar] (tenant: tenant-1)");
    }

    @Test
    void shouldSummarizeCaseRecord() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.CASE)
              .withValue(
                  ImmutableCaseRecordValue.builder()
                      .withCaseKey(123L)
                      .withState(CaseLifecycleState.ACTIVE)
                      .withProcessInstanceKey(123L)
                      .withBpmnProcessId("order-process")
                      .withBusinessId("order-42")
                      .withTenantId("tenant-1")
                      .withTitle("Order #42 for ACME")
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeCase(record);

      // then
      assertThat(summary)
          .isEqualTo(
              "title:Order #42 for ACME state:ACTIVE in <process \"order-process\"[K123]\"order-42\"> (tenant: tenant-1)");
    }

    @Test
    void shouldSummarizeCaseStageRecord() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.CASE_STAGE)
              .withValue(
                  ImmutableCaseStageRecordValue.builder()
                      .withCaseKey(123L)
                      .withElementId("review")
                      .withName("Review")
                      .withState(CaseStageState.ACTIVE)
                      .withProcessInstanceKey(124L)
                      .withBpmnProcessId("order-process")
                      .withTenantId("tenant-1")
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeCaseStage(record);

      // then
      assertThat(summary)
          .isEqualTo("element:\"review\" name:Review state:ACTIVE of case:K123 (tenant: tenant-1)");
    }

    @Test
    void shouldSummarizeCaseStageRecordWithoutName() {
      // given
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.CASE_STAGE)
              .withValue(
                  ImmutableCaseStageRecordValue.builder()
                      .withCaseKey(123L)
                      .withElementId("approve")
                      .withName("")
                      .withState(CaseStageState.NOT_STARTED)
                      .withProcessInstanceKey(124L)
                      .withBpmnProcessId("order-process")
                      .build())
              .build();

      // when
      final var summary = compactRecordLogger.summarizeCaseStage(record);

      // then
      assertThat(summary).isEqualTo("element:\"approve\" state:NOT_STARTED of case:K123");
    }

    @Test
    void shouldSummarizeUsageMetricsWithCounterCorrectly() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var usageMetricsRecord =
          ImmutableRecord.builder()
              .withValueType(ValueType.USAGE_METRIC)
              .withValue(
                  ImmutableUsageMetricRecordValue.builder()
                      .withEventType(EventType.RPI)
                      .withIntervalType(IntervalType.ACTIVE)
                      .withStartTime(1718000000000L)
                      .withEndTime(1718003600000L)
                      .withResetTime(1718001800000L)
                      .withCounterValues(Map.of("tenant1", 42L, "tenant2", 84L))
                      .build())
              .build();

      // when
      final String result = logger.summarizeUsageMetrics(usageMetricsRecord);

      // then
      final String expected =
          "RPI:ACTIVE start[2024-06-10T06:13:20] end[2024-06-10T07:13:20] reset[2024-06-10T06:43:20] metricValues: {tenant1=42, tenant2=84}";
      assertThat(result).isEqualTo(expected);
    }

    @Test
    void shouldSummarizeUsageMetricsWithSetCorrectly() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var usageMetricsRecord =
          ImmutableRecord.builder()
              .withValueType(ValueType.USAGE_METRIC)
              .withValue(
                  ImmutableUsageMetricRecordValue.builder()
                      .withEventType(EventType.TU)
                      .withIntervalType(IntervalType.ACTIVE)
                      .withStartTime(1718000000000L)
                      .withEndTime(1718003600000L)
                      .withResetTime(1718001800000L)
                      .withSetValues(
                          Map.of(
                              "tenant1", Set.of(1234567L, 7654321L), "tenant2", Set.of(9876543L)))
                      .build())
              .build();

      // when
      final String result = logger.summarizeUsageMetrics(usageMetricsRecord);

      // then
      assertThat(result)
          .startsWith(
              "TU:ACTIVE start[2024-06-10T06:13:20] end[2024-06-10T07:13:20] reset[2024-06-10T06:43:20] metricValues: {")
          .satisfies(
              r ->
                  assertThat(r)
                      .containsAnyOf("tenant1=[7654321, 1234567]", "tenant1=[1234567, 7654321]")
                      .contains("tenant2=[9876543]"));
    }

    @Test
    void shouldSummarizeProcessInfoInProcessInstanceRecords() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.PROCESS_INSTANCE)
              .withValue(
                  ImmutableProcessInstanceRecordValue.builder()
                      .withBpmnProcessId("procID")
                      .withBusinessId("bizzID")
                      .withProcessInstanceKey(123L)
                      .build())
              .build();

      // when
      final String result = logger.summarizeProcessInstance(record);

      // then
      assertThat(result)
          .contains(
              """
              in <process "procID"[K123]"bizzID">""");
    }

    @Test
    void shouldSummarizeAgentDefinitionRecord() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_DEFINITION)
              .withValue(
                  ImmutableAgentDefinitionRecordValue.builder()
                      .withAgentDefinitionKey(1L)
                      .withAgentType(AgentDefinitionType.AI_AGENT_TASK)
                      .withName("Customer Support Escalation Agent")
                      .withElementId("Activity_1")
                      .withBpmnProcessId("orderProcess")
                      .withProcessDefinitionKey(2L)
                      .withProcessDefinitionVersion(3)
                      .withProcessDefinitionVersionTag("v1.0")
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentDefinition(record);

      // then
      assertThat(result)
          .isEqualTo(
              "K1 AI_AGENT_TASK @\"Activity_1\" \"Custome..n Agent\" of <process \"orderProcess\"[K2] v3 tag:v1.0>");
    }

    @Test
    void shouldSummarizeAgentDefinitionRecordWithoutName() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_DEFINITION)
              .withValue(
                  ImmutableAgentDefinitionRecordValue.builder()
                      .withAgentDefinitionKey(1L)
                      .withAgentType(AgentDefinitionType.AI_AGENT_TASK)
                      .withElementId("Activity_1")
                      .withBpmnProcessId("orderProcess")
                      .withProcessDefinitionKey(2L)
                      .withProcessDefinitionVersion(3)
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentDefinition(record);

      // then
      assertThat(result)
          .isEqualTo("K1 AI_AGENT_TASK @\"Activity_1\" of <process \"orderProcess\"[K2] v3>");
    }

    @Test
    void shouldSummarizeAgentInstanceRecord() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_INSTANCE)
              .withValue(
                  ImmutableAgentInstanceRecordValue.builder()
                      .withAgentInstanceKey(1L)
                      .withAgentDefinitionKey(4L)
                      .withElementId("Activity_1")
                      .withElementInstanceKey(3L)
                      .withProcessDefinitionKey(2L)
                      .withProcessInstanceKey(5L)
                      .withStatus(AgentInstanceStatus.TOOL_CALLING)
                      .withDefinition(
                          ImmutableAgentInstanceDefinitionValue.builder()
                              .withModel("gpt-4o")
                              .withProvider("openai")
                              .build())
                      .withChangedAttributes(List.of("status", "metrics"))
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentInstance(record);

      // then
      assertThat(result)
          .isEqualTo(
              "K1 def:K4 @\"Activity_1\"[K3] in <process K2[K5]> model:gpt-4o/openai status:TOOL_CALLING changed:[s, m]");
    }

    @Test
    void shouldSummarizeAgentHistoryRecord() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_HISTORY)
              .withValue(
                  ImmutableAgentHistoryRecordValue.builder()
                      .withAgentInstanceKey(1L)
                      .withElementInstanceKey(2L)
                      .withJobKey(3L)
                      .withRole(AgentHistoryRole.ASSISTANT)
                      .withJobLeaseToken("1")
                      .withLoopIteration(2)
                      .withMetrics(
                          ImmutableAgentHistoryMetricsValue.builder()
                              .withInputTokens(100)
                              .withOutputTokens(50)
                              .withDurationMs(1234)
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.TEXT)
                              .withText("I will analyze the customer data")
                              .build())
                      .addToolCalls(
                          ImmutableAgentHistoryEmbeddedToolCallValue.builder()
                              .withToolCallId("call_xyz")
                              .withToolName("getAccount")
                              .withElementId("task_2")
                              .build())
                      .addToolCalls(
                          ImmutableAgentHistoryEmbeddedToolCallValue.builder()
                              .withToolCallId("call_abc")
                              .withToolName("getOrderDetails")
                              .withElementId("task_1")
                              .build())
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentHistory(record);

      // then
      assertThat(result)
          .isEqualTo(
              """
              K1#2 ASSISTANT @K2 K3#1 tokens:100/50 ms:1234
                     I will analyze the customer data
                     calling tools: getAccount, getOrderDetails""");
    }

    @Test
    void shouldSummarizeAgentHistoryWithMultipleObjectContentTypes() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_HISTORY)
              .withValue(
                  ImmutableAgentHistoryRecordValue.builder()
                      .withAgentInstanceKey(1L)
                      .withElementInstanceKey(2L)
                      .withJobKey(3L)
                      .withRole(AgentHistoryRole.TOOL_RESULT)
                      .withJobLeaseToken("1")
                      .withLoopIteration(3)
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.OBJECT)
                              .withObject(Arrays.asList(Map.of("id", 1), Map.of("id", 2)))
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.OBJECT)
                              .withObject(Arrays.asList(10, 20, 30))
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.OBJECT)
                              .withObject(42)
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.OBJECT)
                              .withObject(true)
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.OBJECT)
                              .withObject("search-complete")
                              .build())
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentHistory(record);

      // then
      assertThat(result)
          .isEqualTo(
              """
              K1#3 TOOL_RESULT @K2 K3#1
                     [{id=1}, {id=2}]
                     [10, 20, 30]
                     42
                     true
                     search-complete""");
    }

    @Test
    void shouldSummarizeAgentHistoryDocumentContent() {
      // given
      final var logger = new CompactRecordLogger(List.of());
      final var record =
          ImmutableRecord.builder()
              .withValueType(ValueType.AGENT_HISTORY)
              .withValue(
                  ImmutableAgentHistoryRecordValue.builder()
                      .withAgentInstanceKey(1L)
                      .withElementInstanceKey(2L)
                      .withJobKey(3L)
                      .withRole(AgentHistoryRole.ASSISTANT)
                      .withJobLeaseToken("1")
                      .withLoopIteration(1)
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.DOCUMENT)
                              .withDocumentReference(
                                  ImmutableDocumentReferenceValue.builder()
                                      .withDocumentId("doc-001")
                                      .withStoreId("gcs-store")
                                      .withContentHash("sha256-abc")
                                      .withMetadata(
                                          ImmutableDocumentReferenceMetadataValue.builder()
                                              .withFileName("invoice.pdf")
                                              .build())
                                      .build())
                              .build())
                      .addContent(
                          ImmutableAgentHistoryMessageContentValue.builder()
                              .withContentType(AgentHistoryContentType.DOCUMENT)
                              .withDocumentReference(
                                  ImmutableDocumentReferenceValue.builder()
                                      .withDocumentId("doc-002")
                                      .withStoreId("s3-store")
                                      .withContentHash("sha256-xyz")
                                      .withMetadata(
                                          ImmutableDocumentReferenceMetadataValue.builder().build())
                                      .build())
                              .build())
                      .build())
              .build();

      // when
      final String result = logger.summarizeAgentHistory(record);

      // then
      assertThat(result)
          .isEqualTo(
              """
              K1#1 ASSISTANT @K2 K3#1
                     doc:gcs-store/doc-001 (invoice.pdf)
                     doc:s3-store/doc-002""");
    }
  }
}
