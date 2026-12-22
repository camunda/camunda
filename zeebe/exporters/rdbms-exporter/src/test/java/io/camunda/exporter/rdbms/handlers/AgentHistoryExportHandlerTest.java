/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.rdbms.handlers;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import io.camunda.db.rdbms.write.domain.AgentHistoryDbModel;
import io.camunda.db.rdbms.write.service.AgentHistoryWriter;
import io.camunda.exporter.rdbms.utils.DateUtil;
import io.camunda.search.entities.AgentInstanceHistoryEntity.AgentInstanceHistoryCommitStatus;
import io.camunda.search.entities.ContentItem;
import io.camunda.search.entities.ContentItem.ContentType;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.AgentHistoryIntent;
import io.camunda.zeebe.protocol.record.value.AgentHistoryContentType;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRecordValue;
import io.camunda.zeebe.protocol.record.value.AgentHistoryRole;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryDocumentEntryValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryEmbeddedToolCallValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryMessageContentValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryMetricsValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentHistoryRecordValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentInstanceLimitsValue;
import io.camunda.zeebe.protocol.record.value.ImmutableAgentInstanceToolValue;
import io.camunda.zeebe.protocol.record.value.ImmutableDocumentReferenceMetadataValue;
import io.camunda.zeebe.protocol.record.value.ImmutableDocumentReferenceValue;
import io.camunda.zeebe.test.broker.protocol.ProtocolFactory;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.EnumSource.Mode;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Captor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class AgentHistoryExportHandlerTest {

  private static final Set<AgentHistoryIntent> EXPORTABLE_INTENTS =
      EnumSet.of(
          AgentHistoryIntent.CREATED, AgentHistoryIntent.COMMITTED, AgentHistoryIntent.DISCARDED);

  private final ProtocolFactory factory = new ProtocolFactory();

  @Mock private AgentHistoryWriter writer;
  @Captor private ArgumentCaptor<AgentHistoryDbModel> modelCaptor;

  private AgentHistoryExportHandler handler;

  static Stream<AgentHistoryIntent> exportableIntents() {
    return EXPORTABLE_INTENTS.stream();
  }

  static Stream<AgentHistoryIntent> nonExportableIntents() {
    return Stream.of(AgentHistoryIntent.values())
        .filter(Predicate.not(EXPORTABLE_INTENTS::contains));
  }

  @BeforeEach
  void setUp() {
    handler = new AgentHistoryExportHandler(writer);
  }

  @ParameterizedTest(name = "Should export record with intent: {0}")
  @MethodSource("exportableIntents")
  void shouldExportRecord(final AgentHistoryIntent intent) {
    // given
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(ValueType.AGENT_HISTORY, r -> r.withIntent(intent));

    // when / then
    assertThat(handler.canExport(record)).isTrue();
  }

  @ParameterizedTest(name = "Should not export record with unsupported intent: {0}")
  @MethodSource("nonExportableIntents")
  void shouldNotExportRecord(final AgentHistoryIntent intent) {
    // given
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(ValueType.AGENT_HISTORY, r -> r.withIntent(intent));

    // when / then
    assertThat(handler.canExport(record)).isFalse();
  }

  @Test
  void shouldCallCreateOnCreatedIntent() {
    // given
    final long historyKey = 42L;
    final var recordValue = buildRecordValue();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.CREATED)
                    .withKey(historyKey)
                    .withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final AgentHistoryDbModel model = modelCaptor.getValue();

    // identity fields mapped from record.getKey(), not value.getAgentHistoryKey()
    assertThat(model.agentHistoryKey()).isEqualTo(historyKey);
    assertThat(model.agentInstanceKey()).isEqualTo(recordValue.getAgentInstanceKey());
    assertThat(model.elementInstanceKey()).isEqualTo(recordValue.getElementInstanceKey());
    assertThat(model.processInstanceKey()).isEqualTo(recordValue.getProcessInstanceKey());
    assertThat(model.rootProcessInstanceKey()).isEqualTo(recordValue.getRootProcessInstanceKey());
    assertThat(model.processDefinitionId()).isEqualTo(recordValue.getBpmnProcessId());
    assertThat(model.processDefinitionKey()).isEqualTo(recordValue.getProcessDefinitionKey());
    assertThat(model.tenantId()).isEqualTo(recordValue.getTenantId());
    assertThat(model.partitionId()).isEqualTo(record.getPartitionId());
    assertThat(model.jobKey()).isEqualTo(recordValue.getJobKey());
    assertThat(model.jobLeaseToken()).isEqualTo(recordValue.getJobLeaseToken());
    assertThat(model.loopIteration()).isEqualTo(recordValue.getLoopIteration());

    // role
    assertThat(model.role().name()).isEqualTo(recordValue.getRole().name());

    // commit status derived from intent
    assertThat(model.commitStatus()).isEqualTo(AgentInstanceHistoryCommitStatus.PENDING);

    // producedAt taken from value (non-zero)
    assertThat(model.producedAt())
        .isEqualTo(DateUtil.toOffsetDateTime(Instant.ofEpochMilli(recordValue.getProducedAt())));

    // metrics
    assertThat(model.inputTokens()).isEqualTo(recordValue.getMetrics().getInputTokens());
    assertThat(model.outputTokens()).isEqualTo(recordValue.getMetrics().getOutputTokens());
    assertThat(model.reasoningTokenCount())
        .isEqualTo(recordValue.getMetrics().getReasoningTokenCount());
    assertThat(model.cacheCreationTokenCount())
        .isEqualTo(recordValue.getMetrics().getCacheCreationTokenCount());
    assertThat(model.cacheReadTokenCount())
        .isEqualTo(recordValue.getMetrics().getCacheReadTokenCount());
    assertThat(model.durationMs()).isEqualTo(recordValue.getMetrics().getDurationMs());

    // content and tool calls mapped
    assertThat(model.content()).isNotNull();
    assertThat(model.toolCalls()).isNotNull();
  }

  @Test
  void shouldCallUpdateCommitStatusOnCommittedIntent() {
    // given
    final long historyKey = 43L;
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.COMMITTED)
                    .withKey(historyKey)
                    .withValue(buildRecordValue()));

    // when
    handler.export(record);

    // then
    verify(writer).updateCommitStatus(modelCaptor.capture());
    assertThat(modelCaptor.getValue().agentHistoryKey()).isEqualTo(historyKey);
    assertThat(modelCaptor.getValue().commitStatus())
        .isEqualTo(AgentInstanceHistoryCommitStatus.COMMITTED);
  }

  @Test
  void shouldCallUpdateCommitStatusOnDiscardedIntent() {
    // given
    final long historyKey = 44L;
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.DISCARDED)
                    .withKey(historyKey)
                    .withValue(buildRecordValue()));

    // when
    handler.export(record);

    // then
    verify(writer).updateCommitStatus(modelCaptor.capture());
    assertThat(modelCaptor.getValue().agentHistoryKey()).isEqualTo(historyKey);
    assertThat(modelCaptor.getValue().commitStatus())
        .isEqualTo(AgentInstanceHistoryCommitStatus.DISCARDED);
  }

  @Test
  void shouldMapLoopIterationAsIs() {
    // given — zero and negative values. The exporter mirrors whatever the record carries: it is
    // not its place to "correct" an out-of-contract value, only the engine/connector side is
    // expected to guarantee a positive loopIteration in practice.
    final var zeroLoopIteration =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withLoopIteration(0)
            .build();
    final var negativeLoopIteration =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withLoopIteration(-1)
            .build();

    final Record<AgentHistoryRecordValue> zeroRecord =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.CREATED).withKey(50L).withValue(zeroLoopIteration));
    final Record<AgentHistoryRecordValue> negativeRecord =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.CREATED)
                    .withKey(51L)
                    .withValue(negativeLoopIteration));

    // when — both records exported
    handler.export(zeroRecord);
    handler.export(negativeRecord);

    // then — both values are stored as provided, unchanged
    verify(writer, times(2)).create(modelCaptor.capture());
    assertThat(modelCaptor.getAllValues())
        .extracting(AgentHistoryDbModel::loopIteration)
        .containsExactly(0, -1);
  }

  @Test
  void shouldMapEmptyElementIdToNull() {
    // given — tool call with empty elementId
    final var toolCall =
        ImmutableAgentHistoryEmbeddedToolCallValue.builder()
            .withToolCallId("call-1")
            .withToolName("myTool")
            .withElementId("") // empty → should map to null
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withToolCalls(List.of(toolCall))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(52L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var mappedToolCall = modelCaptor.getValue().toolCallValues().getFirst();
    assertThat(mappedToolCall.elementId()).isNull();
  }

  @Test
  void shouldMapProducedAtFallbackToRecordTimestamp() {
    // given — producedAt=0 means "not set"; handler falls back to record.getTimestamp()
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withProducedAt(0L)
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(53L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    assertThat(modelCaptor.getValue().producedAt())
        .isEqualTo(DateUtil.toOffsetDateTime(Instant.ofEpochMilli(record.getTimestamp())));
  }

  @ParameterizedTest(name = "[{index}] Should map role ''{0}'' to entity role")
  @EnumSource(
      value = AgentHistoryRole.class,
      names = {"UNSPECIFIED"},
      mode = Mode.EXCLUDE)
  void shouldMapAllRoles(final AgentHistoryRole protocolRole) {
    // given
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withRole(protocolRole)
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(54L).withValue(recordValue));

    // when
    handler.export(record);

    // then — entity role name matches protocol role name
    verify(writer).create(modelCaptor.capture());
    assertThat(modelCaptor.getValue().role().name()).isEqualTo(protocolRole.name());
  }

  @Test
  void shouldThrowOnUnspecifiedRole() {
    // given
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withRole(AgentHistoryRole.UNSPECIFIED)
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(55L).withValue(recordValue));

    // when / then
    assertThatThrownBy(() -> handler.export(record)).isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest(name = "[{index}] Should map content type ''{0}''")
  @EnumSource(
      value = AgentHistoryContentType.class,
      names = {"UNSPECIFIED"},
      mode = Mode.EXCLUDE)
  void shouldMapAllContentTypes(final AgentHistoryContentType protocolContentType) {
    // given — one content block of the given type
    final var contentBuilder =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(protocolContentType)
            .withText("someText");
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(contentBuilder.build()))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(56L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var mappedItem = modelCaptor.getValue().contentItems().getFirst();
    assertThat(mappedItem.contentType().name()).isEqualTo(protocolContentType.name());
  }

  @Test
  void shouldThrowOnUnspecifiedContentType() {
    // given
    final var content =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.UNSPECIFIED)
            .withText("ignored")
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(content))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(57L).withValue(recordValue));

    // when / then
    assertThatThrownBy(() -> handler.export(record)).isInstanceOf(IllegalStateException.class);
  }

  @ParameterizedTest(name = "Should map commit status for intent: {0}")
  @EnumSource(
      value = AgentHistoryIntent.class,
      names = {"CREATED", "COMMITTED", "DISCARDED"})
  void shouldMapCommitStatusFromIntent(final AgentHistoryIntent intent) {
    // given
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(intent).withKey(58L).withValue(buildRecordValue()));

    // when
    handler.export(record);

    // then
    if (intent == AgentHistoryIntent.CREATED) {
      verify(writer).create(modelCaptor.capture());
    } else {
      verify(writer).updateCommitStatus(modelCaptor.capture());
    }

    final AgentInstanceHistoryCommitStatus expected =
        switch (intent) {
          case CREATED -> AgentInstanceHistoryCommitStatus.PENDING;
          case COMMITTED -> AgentInstanceHistoryCommitStatus.COMMITTED;
          case DISCARDED -> AgentInstanceHistoryCommitStatus.DISCARDED;
          default -> throw new IllegalStateException("unexpected intent in test: " + intent);
        };
    assertThat(modelCaptor.getValue().commitStatus()).isEqualTo(expected);
  }

  @ParameterizedTest(name = "Should map COMMITTED and DISCARDED records without throwing: {0}")
  @EnumSource(
      value = AgentHistoryIntent.class,
      names = {"COMMITTED", "DISCARDED"})
  void shouldMapCommittedAndDiscardedWithoutThrowing(final AgentHistoryIntent intent) {
    // given
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(intent).withKey(59L).withValue(buildRecordValue()));

    // when / then — no exception thrown
    handler.export(record);
    verify(writer).updateCommitStatus(modelCaptor.capture());
    assertThat(modelCaptor.getValue()).isNotNull();
  }

  @Test
  void shouldMapTextContentType() {
    // given — TEXT content item
    final var content =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.TEXT)
            .withText("hello")
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(content))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(60L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var mappedItem = modelCaptor.getValue().contentItems().getFirst();
    assertThat(mappedItem.contentType()).isEqualTo(ContentType.TEXT);
    assertThat(mappedItem.text()).isEqualTo("hello");
    assertThat(mappedItem.documentReference()).isNull();
  }

  @Test
  void shouldMapDocumentContentType() {
    // given — DOCUMENT content item with a fully-populated document reference
    final long expiresAtMs = 1_800_000_000_000L;
    final long docProcessInstanceKey = 999L;
    final var metadata =
        ImmutableDocumentReferenceMetadataValue.builder()
            .withExpiresAt(expiresAtMs)
            .withSize(2048L)
            .withProcessInstanceKey(docProcessInstanceKey)
            .withContentType("application/pdf")
            .withFileName("report.pdf")
            .withProcessDefinitionId("my-process")
            .build();
    final var docRef =
        ImmutableDocumentReferenceValue.builder()
            .withDocumentId("doc-42")
            .withStoreId("store-1")
            .withContentHash("sha256abc")
            .withMetadata(metadata)
            .build();
    final var documentContent =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.DOCUMENT)
            .withDocumentReference(docRef)
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(documentContent))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(61L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var mappedItem = modelCaptor.getValue().contentItems().getFirst();
    assertThat(mappedItem.contentType()).isEqualTo(ContentType.DOCUMENT);
    assertThat(mappedItem.text()).isNull();
    final var mappedRef = mappedItem.documentReference();
    assertThat(mappedRef).isNotNull();
    assertThat(mappedRef.documentId()).isEqualTo("doc-42");
    assertThat(mappedRef.storeId()).isEqualTo("store-1");
    assertThat(mappedRef.contentHash()).isEqualTo("sha256abc");
    assertThat(mappedRef.metadata()).isNotNull();
    assertThat(mappedRef.metadata().expiresAt())
        .isEqualTo(DateUtil.toOffsetDateTime(Instant.ofEpochMilli(expiresAtMs)));
    assertThat(mappedRef.metadata().processInstanceKey()).isEqualTo(docProcessInstanceKey);
    assertThat(mappedRef.metadata().processDefinitionId()).isEqualTo("my-process");
  }

  @Test
  void shouldMapDocumentHandleAndDelivery() {
    // given — one document block with a handle and a delivery, one without
    final var docRef =
        ImmutableDocumentReferenceValue.builder()
            .withDocumentId("doc-42")
            .withStoreId("store-1")
            .withContentHash("sha256abc")
            .withMetadata(
                ImmutableDocumentReferenceMetadataValue.builder()
                    .withContentType("application/pdf")
                    .withFileName("report.pdf")
                    .build())
            .build();
    final var handle =
        Map.<String, Object>of(
            "type", "camunda.agenticai.documentHandle", "id", "doc_8e43b2a46a99");
    final var withHandle =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.DOCUMENT)
            .withDocumentReference(docRef)
            .withHandle(handle)
            .withDelivery("REFERENCE")
            .build();
    final var withoutHandle =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.DOCUMENT)
            .withDocumentReference(docRef)
            .withDelivery("")
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(withHandle, withoutHandle))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(61L).withValue(recordValue));

    // when
    handler.export(record);

    // then — the fields are kept as sent; an empty delivery is stored as absent
    verify(writer).create(modelCaptor.capture());
    assertThat(modelCaptor.getValue().contentItems())
        .extracting(ContentItem::handle, ContentItem::delivery)
        .containsExactly(tuple(handle, "REFERENCE"), tuple(null, null));
  }

  @Test
  void shouldMapArgumentDocumentsOfToolCalls() {
    // given
    final var handle =
        Map.<String, Object>of(
            "type", "camunda.agenticai.documentHandle", "id", "doc_5a7d3c1e9b02");
    final var docRef =
        ImmutableDocumentReferenceValue.builder()
            .withDocumentId("doc-42")
            .withStoreId("store-1")
            .withContentHash("sha256abc")
            .withMetadata(
                ImmutableDocumentReferenceMetadataValue.builder()
                    .withContentType("application/pdf")
                    .withFileName("report.pdf")
                    .build())
            .build();
    final var withDocuments =
        ImmutableAgentHistoryEmbeddedToolCallValue.builder()
            .withToolCallId("call-1")
            .withToolName("read")
            .withArgumentDocuments(
                List.of(
                    ImmutableAgentHistoryDocumentEntryValue.builder()
                        .withHandle(handle)
                        .withDocumentReference(docRef)
                        .build()))
            .build();
    final var withoutDocuments =
        ImmutableAgentHistoryEmbeddedToolCallValue.builder()
            .withToolCallId("call-2")
            .withToolName("search")
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withToolCalls(List.of(withDocuments, withoutDocuments))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(62L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var toolCalls = modelCaptor.getValue().toolCallValues();
    assertThat(toolCalls).hasSize(2);
    assertThat(toolCalls.get(0).argumentDocuments())
        .singleElement()
        .satisfies(
            entry -> {
              assertThat(entry.handle()).isEqualTo(handle);
              assertThat(entry.documentReference().documentId()).isEqualTo("doc-42");
            });
    assertThat(toolCalls.get(1).argumentDocuments()).isEmpty();
  }

  @Test
  void shouldMapNonMapObjectContent() {
    // given — OBJECT content with a non-map value (array of scalars)
    final var arrayValue = List.of(10, 20, 30);
    final var content =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.OBJECT)
            .withObject(arrayValue)
            .build();
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withContent(List.of(content))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(62L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var mappedItem = modelCaptor.getValue().contentItems().getFirst();
    assertThat(mappedItem.contentType()).isEqualTo(ContentType.OBJECT);
    assertThat(mappedItem.text()).isNull();
    assertThat(mappedItem.documentReference()).isNull();
    assertThat(mappedItem.object()).isEqualTo(arrayValue);
  }

  @Test
  void shouldMapConfigurationFields() {
    // given — a CONFIGURATION item that touched
    // historyItemId/tools/model/provider/limits/systemPrompt
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withRole(AgentHistoryRole.CONFIGURATION)
            .withHistoryItemId("history-item-1")
            .withTools(
                List.of(
                    ImmutableAgentInstanceToolValue.builder()
                        .withName("search")
                        .withDescription("Searches the web")
                        .withElementId("Task_1")
                        .build()))
            .withModel("gpt-4o")
            .withProvider("openai")
            .withLimits(
                ImmutableAgentInstanceLimitsValue.builder()
                    .withMaxTokens(1000L)
                    .withMaxModelCalls(10)
                    .withMaxToolCalls(5)
                    .build())
            .withSystemPrompt(
                List.of(
                    ImmutableAgentHistoryMessageContentValue.builder()
                        .withContentType(AgentHistoryContentType.TEXT)
                        .withText("You are a helpful assistant.")
                        .build()))
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(64L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var model = modelCaptor.getValue();
    assertThat(model.historyItemId()).isEqualTo("history-item-1");
    assertThat(model.toolValues()).hasSize(1);
    assertThat(model.toolValues().getFirst().name()).isEqualTo("search");
    assertThat(model.toolValues().getFirst().description()).isEqualTo("Searches the web");
    assertThat(model.toolValues().getFirst().elementId()).isEqualTo("Task_1");
    assertThat(model.model()).isEqualTo("gpt-4o");
    assertThat(model.provider()).isEqualTo("openai");
    assertThat(model.maxTokens()).isEqualTo(1000L);
    assertThat(model.maxModelCalls()).isEqualTo(10);
    assertThat(model.maxToolCalls()).isEqualTo(5);
    assertThat(model.systemPromptItems()).hasSize(1);
    assertThat(model.systemPromptItems().getFirst().text())
        .isEqualTo("You are a helpful assistant.");
  }

  @Test
  void shouldMapUntouchedConfigurationFields() {
    // given — a non-CONFIGURATION item (protocol defaults: empty historyItemId/tools/model/
    // provider/systemPrompt, all-sentinel limits)
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r ->
                r.withIntent(AgentHistoryIntent.CREATED)
                    .withKey(65L)
                    .withValue(buildRecordValue()));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var model = modelCaptor.getValue();
    assertThat(model.historyItemId()).isNull();
    assertThat(model.toolValues()).isEmpty();
    assertThat(model.model()).isNull();
    assertThat(model.provider()).isNull();
    // the three DB columns stay null (not -1) — a storage-only optimization; the read mapper
    // defaults them back to -1 (AgentHistoryEntityMapper.toLimits())
    assertThat(model.maxTokens()).isNull();
    assertThat(model.maxModelCalls()).isNull();
    assertThat(model.maxToolCalls()).isNull();
    assertThat(model.systemPromptItems()).isEmpty();
  }

  @Test
  void shouldMapPartiallyConfiguredLimitsIndependently() {
    // given — a CONFIGURATION item that only set maxTokens, leaving maxModelCalls/maxToolCalls at
    // the protocol sentinel (-1)
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withRole(AgentHistoryRole.CONFIGURATION)
            .withLimits(
                ImmutableAgentInstanceLimitsValue.builder()
                    .withMaxTokens(1000L)
                    .withMaxModelCalls(-1)
                    .withMaxToolCalls(-1)
                    .build())
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(66L).withValue(recordValue));

    // when
    handler.export(record);

    // then — the configured field is stored as-is; the untouched ones stay null (not -1), same as
    // a fully-untouched item
    verify(writer).create(modelCaptor.capture());
    final var model = modelCaptor.getValue();
    assertThat(model.maxTokens()).isEqualTo(1000L);
    assertThat(model.maxModelCalls()).isNull();
    assertThat(model.maxToolCalls()).isNull();
  }

  @Test
  void shouldMapUnsetMetricsToNull() {
    // given — -1L is the protocol sentinel meaning "metrics not provided", for all six fields
    final var recordValue =
        ImmutableAgentHistoryRecordValue.builder()
            .from(buildRecordValue())
            .withMetrics(
                ImmutableAgentHistoryMetricsValue.builder()
                    .withInputTokens(-1L)
                    .withOutputTokens(-1L)
                    .withReasoningTokenCount(-1L)
                    .withCacheCreationTokenCount(-1L)
                    .withCacheReadTokenCount(-1L)
                    .withDurationMs(-1L)
                    .build())
            .build();
    final Record<AgentHistoryRecordValue> record =
        factory.generateRecord(
            ValueType.AGENT_HISTORY,
            r -> r.withIntent(AgentHistoryIntent.CREATED).withKey(63L).withValue(recordValue));

    // when
    handler.export(record);

    // then
    verify(writer).create(modelCaptor.capture());
    final var model = modelCaptor.getValue();
    assertThat(model.inputTokens()).isNull();
    assertThat(model.outputTokens()).isNull();
    assertThat(model.reasoningTokenCount()).isNull();
    assertThat(model.cacheCreationTokenCount()).isNull();
    assertThat(model.cacheReadTokenCount()).isNull();
    assertThat(model.durationMs()).isNull();
  }

  /**
   * Builds a fully-populated record value that will not throw during export. In particular: - role
   * is non-UNSPECIFIED - metrics is populated - content has a TEXT item (no UNSPECIFIED content
   * type) - producedAt is > 0
   */
  private AgentHistoryRecordValue buildRecordValue() {
    final var textContent =
        ImmutableAgentHistoryMessageContentValue.builder()
            .withContentType(AgentHistoryContentType.TEXT)
            .withText("test content")
            .build();
    final var toolCall =
        ImmutableAgentHistoryEmbeddedToolCallValue.builder()
            .withToolCallId("call-1")
            .withToolName("myTool")
            .withElementId("el-1")
            .build();
    return ImmutableAgentHistoryRecordValue.builder()
        .withAgentHistoryKey(1L)
        .withAgentInstanceKey(100L)
        .withElementInstanceKey(200L)
        .withProcessInstanceKey(300L)
        .withRootProcessInstanceKey(400L)
        .withBpmnProcessId("myProcess")
        .withProcessDefinitionKey(500L)
        .withTenantId("myTenant")
        .withJobKey(600L)
        .withJobLeaseToken("myLease")
        .withLoopIteration(1)
        .withRole(AgentHistoryRole.ASSISTANT)
        .withProducedAt(1_700_000_000_000L)
        .withContent(List.of(textContent))
        .withToolCalls(List.of(toolCall))
        .withMetrics(
            ImmutableAgentHistoryMetricsValue.builder()
                .withInputTokens(10L)
                .withOutputTokens(5L)
                .withReasoningTokenCount(7L)
                .withCacheCreationTokenCount(3L)
                .withCacheReadTokenCount(2L)
                .withDurationMs(100L)
                .build())
        .build();
  }
}
