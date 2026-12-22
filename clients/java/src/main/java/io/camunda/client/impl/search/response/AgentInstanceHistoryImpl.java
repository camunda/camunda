/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.client.impl.search.response;

import io.camunda.client.api.command.AgentInstanceDocumentEntry;
import io.camunda.client.api.command.AgentInstanceDocumentHandle;
import io.camunda.client.api.command.AgentInstanceHistoryContent;
import io.camunda.client.api.command.AgentInstanceHistoryContent.DocumentContent;
import io.camunda.client.api.command.AgentInstanceHistoryContent.ObjectContent;
import io.camunda.client.api.command.AgentInstanceHistoryContent.TextContent;
import io.camunda.client.api.command.AgentInstanceHistoryMetrics;
import io.camunda.client.api.command.AgentInstanceHistoryToolCall;
import io.camunda.client.api.search.enums.AgentInstanceDocumentDelivery;
import io.camunda.client.api.search.enums.AgentInstanceHistoryCommitStatus;
import io.camunda.client.api.search.enums.AgentInstanceHistoryRole;
import io.camunda.client.api.search.response.AgentInstance;
import io.camunda.client.api.search.response.AgentInstanceHistory;
import io.camunda.client.impl.response.DocumentReferenceResponseImpl;
import io.camunda.client.impl.util.EnumUtil;
import io.camunda.client.impl.util.ParseUtil;
import io.camunda.client.protocol.rest.AgentInstanceDocumentContent;
import io.camunda.client.protocol.rest.AgentInstanceHistoryItemMetrics;
import io.camunda.client.protocol.rest.AgentInstanceHistoryItemResult;
import io.camunda.client.protocol.rest.AgentInstanceLimits;
import io.camunda.client.protocol.rest.AgentInstanceMessageContent;
import io.camunda.client.protocol.rest.AgentInstanceObjectContent;
import io.camunda.client.protocol.rest.AgentInstanceTextContent;
import io.camunda.client.protocol.rest.AgentInstanceToolCall;
import io.camunda.client.protocol.rest.AgentTool;
import io.camunda.client.protocol.rest.DocumentReference;
import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

public class AgentInstanceHistoryImpl implements AgentInstanceHistory {

  private final long historyItemKey;
  private final long agentInstanceKey;
  private final long elementInstanceKey;
  private final long jobKey;
  private final String jobLeaseToken;
  private final int loopIteration;
  private final AgentInstanceHistoryRole role;
  private final List<AgentInstanceHistoryContent> content;
  private final List<AgentInstanceHistoryToolCall> toolCalls;
  private final AgentInstanceHistoryMetrics metrics;
  private final AgentInstanceHistoryCommitStatus commitStatus;
  private final OffsetDateTime producedAt;
  private final String historyItemId;
  private final List<AgentInstance.Tool> tools;
  private final String model;
  private final String provider;
  private final AgentInstance.Limits limits;
  private final List<AgentInstanceHistoryContent> systemPrompt;

  public AgentInstanceHistoryImpl(final AgentInstanceHistoryItemResult result) {
    historyItemKey = Long.parseLong(result.getHistoryItemKey());
    agentInstanceKey = Long.parseLong(result.getAgentInstanceKey());
    elementInstanceKey = Long.parseLong(result.getElementInstanceKey());
    jobKey = Long.parseLong(result.getJobKey());
    jobLeaseToken = result.getJobLeaseToken();
    loopIteration = result.getLoopIteration();
    role = EnumUtil.convert(result.getRole(), AgentInstanceHistoryRole.class);
    content =
        result.getContent() != null
            ? result.getContent().stream()
                .map(AgentInstanceHistoryImpl::toContent)
                .collect(Collectors.toList())
            : Collections.emptyList();
    toolCalls =
        result.getToolCalls() != null
            ? result.getToolCalls().stream()
                .map(AgentInstanceHistoryImpl::toToolCall)
                .collect(Collectors.toList())
            : Collections.emptyList();
    metrics = toMetrics(result.getMetrics());
    commitStatus =
        EnumUtil.convert(result.getCommitStatus(), AgentInstanceHistoryCommitStatus.class);
    producedAt = ParseUtil.parseOffsetDateTimeOrNull(result.getProducedAt());
    historyItemId = result.getHistoryItemId();
    tools =
        result.getTools() != null
            ? result.getTools().stream().map(ToolImpl::new).collect(Collectors.toList())
            : Collections.emptyList();
    model = result.getModel();
    provider = result.getProvider();
    limits = result.getLimits() != null ? new LimitsImpl(result.getLimits()) : null;
    systemPrompt =
        result.getSystemPrompt() != null
            ? result.getSystemPrompt().stream()
                .map(AgentInstanceHistoryImpl::toContent)
                .collect(Collectors.toList())
            : Collections.emptyList();
  }

  @Override
  public long getHistoryItemKey() {
    return historyItemKey;
  }

  @Override
  public long getAgentInstanceKey() {
    return agentInstanceKey;
  }

  @Override
  public long getElementInstanceKey() {
    return elementInstanceKey;
  }

  @Override
  public long getJobKey() {
    return jobKey;
  }

  @Override
  public String getJobLeaseToken() {
    return jobLeaseToken;
  }

  @Override
  public int getLoopIteration() {
    return loopIteration;
  }

  @Override
  public AgentInstanceHistoryRole getRole() {
    return role;
  }

  @Override
  public List<AgentInstanceHistoryContent> getContent() {
    return content;
  }

  @Override
  public List<AgentInstanceHistoryToolCall> getToolCalls() {
    return toolCalls;
  }

  @Override
  public AgentInstanceHistoryMetrics getMetrics() {
    return metrics;
  }

  @Override
  public AgentInstanceHistoryCommitStatus getCommitStatus() {
    return commitStatus;
  }

  @Override
  public OffsetDateTime getProducedAt() {
    return producedAt;
  }

  @Override
  public String getHistoryItemId() {
    return historyItemId;
  }

  @Override
  public List<AgentInstance.Tool> getTools() {
    return tools;
  }

  @Override
  public String getModel() {
    return model;
  }

  @Override
  public String getProvider() {
    return provider;
  }

  @Override
  public AgentInstance.Limits getLimits() {
    return limits;
  }

  @Override
  public List<AgentInstanceHistoryContent> getSystemPrompt() {
    return systemPrompt;
  }

  static AgentInstanceHistoryContent toContent(final AgentInstanceMessageContent proto) {
    if (proto instanceof AgentInstanceTextContent) {
      return new TextContent(((AgentInstanceTextContent) proto).getText());
    } else if (proto instanceof AgentInstanceDocumentContent) {
      final AgentInstanceDocumentContent document = (AgentInstanceDocumentContent) proto;
      final Object ref = document.getDocumentReference();
      return new DocumentContent(
          ref != null ? new DocumentReferenceResponseImpl((DocumentReference) ref) : null,
          document.getHandle() == null ? null : toHandle(document.getHandle()),
          EnumUtil.convert(document.getDelivery(), AgentInstanceDocumentDelivery.class));
    } else if (proto instanceof AgentInstanceObjectContent) {
      return new ObjectContent(((AgentInstanceObjectContent) proto).getObject());
    }
    return null;
  }

  @SuppressWarnings("unchecked")
  private static AgentInstanceHistoryToolCall toToolCall(final AgentInstanceToolCall proto) {
    return new AgentInstanceHistoryToolCall()
        .toolCallId(proto.getToolCallId())
        .toolName(proto.getToolName())
        .elementId(proto.getElementId())
        .arguments(proto.getArguments() != null ? (Map<String, Object>) proto.getArguments() : null)
        .argumentDocuments(
            proto.getArgumentDocuments().stream()
                .map(
                    entry ->
                        new AgentInstanceDocumentEntry(
                            toHandle(entry.getHandle()),
                            new DocumentReferenceResponseImpl(entry.getDocumentReference())))
                .collect(Collectors.toList()));
  }

  private static AgentInstanceDocumentHandle toHandle(
      final io.camunda.client.protocol.rest.AgentInstanceDocumentHandle proto) {
    return new AgentInstanceDocumentHandle(proto.getType(), proto.getId());
  }

  private static AgentInstanceHistoryMetrics toMetrics(
      final AgentInstanceHistoryItemMetrics proto) {
    if (proto == null) {
      return null;
    }
    // Every field on the wire type is nullable ("Null when not provided") and partial nulls are
    // preserved rather than defaulted upstream, so each field must be guarded individually before
    // unboxing into the primitive-accepting fluent setters below.
    final AgentInstanceHistoryMetrics metrics = new AgentInstanceHistoryMetrics();
    if (proto.getInputTokens() != null) {
      metrics.inputTokens(proto.getInputTokens());
    }
    if (proto.getOutputTokens() != null) {
      metrics.outputTokens(proto.getOutputTokens());
    }
    if (proto.getReasoningTokenCount() != null) {
      metrics.reasoningTokenCount(proto.getReasoningTokenCount());
    }
    if (proto.getCacheCreationTokenCount() != null) {
      metrics.cacheCreationTokenCount(proto.getCacheCreationTokenCount());
    }
    if (proto.getCacheReadTokenCount() != null) {
      metrics.cacheReadTokenCount(proto.getCacheReadTokenCount());
    }
    if (proto.getDurationMs() != null) {
      metrics.durationMs(proto.getDurationMs());
    }
    return metrics;
  }

  private static class LimitsImpl implements AgentInstance.Limits {

    private final int maxModelCalls;
    private final int maxToolCalls;
    private final long maxTokens;

    LimitsImpl(final AgentInstanceLimits proto) {
      maxModelCalls = proto.getMaxModelCalls();
      maxToolCalls = proto.getMaxToolCalls();
      maxTokens = proto.getMaxTokens();
    }

    @Override
    public int getMaxModelCalls() {
      return maxModelCalls;
    }

    @Override
    public int getMaxToolCalls() {
      return maxToolCalls;
    }

    @Override
    public long getMaxTokens() {
      return maxTokens;
    }
  }

  private static class ToolImpl implements AgentInstance.Tool {

    private final String name;
    private final String description;
    private final String elementId;

    ToolImpl(final AgentTool proto) {
      name = proto.getName();
      description = proto.getDescription();
      elementId = proto.getElementId();
    }

    @Override
    public String getName() {
      return name;
    }

    @Override
    public String getDescription() {
      return description;
    }

    @Override
    public String getElementId() {
      return elementId;
    }
  }
}
