/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.it.client;

import static io.camunda.it.util.TestHelper.deployProcessAndWaitForIt;
import static io.camunda.it.util.TestHelper.startProcessInstance;
import static io.camunda.it.util.TestHelper.waitForElementInstances;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.client.CamundaClient;
import io.camunda.client.api.command.AgentInstanceDocumentEntry;
import io.camunda.client.api.command.AgentInstanceDocumentHandle;
import io.camunda.client.api.command.AgentInstanceHistoryContent;
import io.camunda.client.api.command.AgentInstanceHistoryContent.DocumentContent;
import io.camunda.client.api.command.AgentInstanceHistoryContent.TextContent;
import io.camunda.client.api.command.AgentInstanceHistoryItem;
import io.camunda.client.api.command.AgentInstanceHistoryToolCall;
import io.camunda.client.api.response.ActivatedJob;
import io.camunda.client.api.response.DocumentReferenceResponse;
import io.camunda.client.api.search.enums.AgentInstanceDocumentDelivery;
import io.camunda.client.api.search.enums.AgentInstanceHistoryRole;
import io.camunda.qa.util.multidb.MultiDbTest;
import io.camunda.zeebe.model.bpmn.Bpmn;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;

/**
 * Round-trips the handle and delivery of document content blocks and the argument documents of tool
 * calls through the full stack: client, broker, engine, exporter, secondary storage and the search
 * API. Runs against every supported secondary storage.
 */
@MultiDbTest
public class AgentInstanceHistoryDocumentIT {

  private static final String SERVICE_TASK_ID = "agentTask";
  private static final String PROCESS_ID = "agentHistoryDocumentProcess";
  private static final String AGENT_JOB_TYPE = "agent-task";
  private static final String HANDLE_TYPE = "camunda.agenticai.documentHandle";

  private static CamundaClient camundaClient;

  @Test
  void shouldRoundTripDocumentHandleDeliveryAndArgumentDocuments() {
    // given
    final var processModel =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent()
            .serviceTask(
                SERVICE_TASK_ID, t -> t.zeebeJobType(AGENT_JOB_TYPE).zeebeAiAgentTaskDefinition())
            .endEvent()
            .done();
    final var process =
        deployProcessAndWaitForIt(camundaClient, processModel, "agent-history-document.bpmn");
    final long processInstanceKey =
        startProcessInstance(camundaClient, process.getBpmnProcessId()).getProcessInstanceKey();
    waitForElementInstances(
        camundaClient, f -> f.elementId(SERVICE_TASK_ID).processInstanceKey(processInstanceKey), 1);
    final long elementInstanceKey =
        camundaClient
            .newElementInstanceSearchRequest()
            .filter(f -> f.elementId(SERVICE_TASK_ID).processInstanceKey(processInstanceKey))
            .execute()
            .items()
            .getFirst()
            .getElementInstanceKey();
    final var job = activateAgenticJob();
    final long agentInstanceKey = createAgentInstance(elementInstanceKey, job);

    final var referenced = createDocument("referenced");
    final var inlined = createDocument("inlined");
    final var unhandled = createDocument("unhandled");
    final var argument = createDocument("argument");
    final var referencedHandle = new AgentInstanceDocumentHandle(HANDLE_TYPE, "doc_8e43b2a46a99");
    final var inlinedHandle = new AgentInstanceDocumentHandle(HANDLE_TYPE, "doc_1f0c9b7d2e44");
    final var argumentHandle = new AgentInstanceDocumentHandle(HANDLE_TYPE, "doc_5a7d3c1e9b02");
    final var userItemId = UUID.randomUUID().toString();
    final var assistantItemId = UUID.randomUUID().toString();

    // when
    camundaClient
        .newUpdateAgentInstanceCommand(agentInstanceKey)
        .elementInstanceKey(elementInstanceKey)
        .jobKey(job.getKey())
        .jobLeaseToken(job.getJobLeaseToken())
        .history(
            List.of(
                new AgentInstanceHistoryItem()
                    .historyItemId(userItemId)
                    .loopIteration(1)
                    .role(AgentInstanceHistoryRole.USER)
                    .content(
                        List.of(
                            AgentInstanceHistoryContent.text("see the documents"),
                            AgentInstanceHistoryContent.document(
                                referenced,
                                referencedHandle,
                                AgentInstanceDocumentDelivery.REFERENCE),
                            AgentInstanceHistoryContent.document(
                                inlined, inlinedHandle, AgentInstanceDocumentDelivery.CONTENT),
                            AgentInstanceHistoryContent.document(unhandled)))
                    .producedAt(OffsetDateTime.now()),
                new AgentInstanceHistoryItem()
                    .historyItemId(assistantItemId)
                    .loopIteration(1)
                    .role(AgentInstanceHistoryRole.ASSISTANT)
                    .content(List.of(AgentInstanceHistoryContent.text("reading the document")))
                    .producedAt(OffsetDateTime.now())
                    .toolCalls(
                        List.of(
                            new AgentInstanceHistoryToolCall()
                                .toolCallId("call-1")
                                .toolName("read_document")
                                .elementId(SERVICE_TASK_ID)
                                .arguments(Map.of("document", "doc_5a7d3c1e9b02"))
                                .argumentDocuments(
                                    List.of(
                                        new AgentInstanceDocumentEntry(
                                            argumentHandle, argument)))))))
        .execute();
    camundaClient.newCompleteCommand(job).execute();

    // then
    Awaitility.await("document fields are searchable via secondary storage")
        .atMost(Duration.ofSeconds(30))
        .ignoreExceptions()
        .untilAsserted(
            () -> {
              final var items =
                  camundaClient
                      .newAgentInstanceHistorySearchRequest(agentInstanceKey)
                      .filter(f -> f.role(AgentInstanceHistoryRole.USER))
                      .execute()
                      .items();
              assertThat(items).hasSize(1);
              final var content = items.getFirst().getContent();
              assertThat(content).hasSize(4).first().isInstanceOf(TextContent.class);
              assertDocument(
                  content.get(1),
                  referenced,
                  referencedHandle,
                  AgentInstanceDocumentDelivery.REFERENCE);
              assertDocument(
                  content.get(2), inlined, inlinedHandle, AgentInstanceDocumentDelivery.CONTENT);
              assertDocument(
                  content.get(3), unhandled, null, AgentInstanceDocumentDelivery.CONTENT);

              final var assistantItems =
                  camundaClient
                      .newAgentInstanceHistorySearchRequest(agentInstanceKey)
                      .filter(f -> f.role(AgentInstanceHistoryRole.ASSISTANT))
                      .execute()
                      .items();
              assertThat(assistantItems).hasSize(1);
              final var toolCalls = assistantItems.getFirst().getToolCalls();
              assertThat(toolCalls)
                  .singleElement()
                  .satisfies(
                      toolCall -> {
                        assertThat(toolCall.getToolCallId()).isEqualTo("call-1");
                        assertThat(toolCall.getArguments())
                            .isEqualTo(Map.of("document", "doc_5a7d3c1e9b02"));
                        assertThat(toolCall.getArgumentDocuments())
                            .singleElement()
                            .satisfies(
                                entry -> {
                                  assertThat(entry.getHandle()).isEqualTo(argumentHandle);
                                  assertThat(entry.getDocumentReference().getDocumentId())
                                      .isEqualTo(argument.getDocumentId());
                                });
                      });
            });
  }

  private static void assertDocument(
      final AgentInstanceHistoryContent block,
      final DocumentReferenceResponse expectedDocument,
      final AgentInstanceDocumentHandle expectedHandle,
      final AgentInstanceDocumentDelivery expectedDelivery) {
    assertThat(block).isInstanceOf(DocumentContent.class);
    final var document = (DocumentContent) block;
    assertThat(document.getDocumentReference().getDocumentId())
        .isEqualTo(expectedDocument.getDocumentId());
    assertThat(document.getHandle()).isEqualTo(expectedHandle);
    assertThat(document.getDelivery()).isEqualTo(expectedDelivery);
  }

  private static DocumentReferenceResponse createDocument(final String content) {
    return camundaClient.newCreateDocumentCommand().content(content.getBytes()).send().join();
  }

  private long createAgentInstance(final long elementInstanceKey, final ActivatedJob job) {
    return camundaClient
        .newCreateAgentInstanceCommand()
        .elementInstanceKey(elementInstanceKey)
        .jobKey(job.getKey())
        .jobLeaseToken(job.getJobLeaseToken())
        .history(
            List.of(
                new AgentInstanceHistoryItem()
                    .historyItemId(UUID.randomUUID().toString())
                    .loopIteration(1)
                    .role(AgentInstanceHistoryRole.CONFIGURATION)
                    .content(List.of(AgentInstanceHistoryContent.text("configuration")))
                    .producedAt(OffsetDateTime.now())
                    .model("test-model")
                    .provider("test-provider")
                    .systemPrompt(
                        List.of(AgentInstanceHistoryContent.text("You are a helpful assistant.")))))
        .execute()
        .getAgentInstanceKey();
  }

  private ActivatedJob activateAgenticJob() {
    final var activatedJobs =
        camundaClient
            .newActivateJobsCommand()
            .jobType(AGENT_JOB_TYPE)
            .maxJobsToActivate(1)
            .withLease(true)
            .timeout(Duration.ofMinutes(5))
            .execute()
            .getJobs();
    assertThat(activatedJobs).as("expected to activate one agent job").isNotEmpty();
    return activatedJobs.getFirst();
  }
}
