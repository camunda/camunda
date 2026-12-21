/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.common;

import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * Describes the business role of an expression and, optionally, the specific element it belongs to,
 * so that {@link ExpressionProcessor} can build failure messages that identify what failed and what
 * it targets instead of the generic "the expression" wording.
 *
 * <p>For example, a label with {@code kind} {@code "condition expression"} and {@code target}
 * {@code "sequence flow 's2'"} turns a generic failure message such as:
 *
 * <pre>Expected result of the expression 'foo &gt; 10' to be 'BOOLEAN', but was 'NULL'.</pre>
 *
 * into:
 *
 * <pre>
 * Expected result of the condition expression 'foo &gt; 10' of sequence flow 's2' to be
 * 'BOOLEAN', but was 'NULL'.
 * </pre>
 *
 * <p>Use {@link #NONE} when no additional context should be added to the failure message, which
 * preserves the original generic wording. A label may have a {@code kind} without a {@code target}
 * (e.g. when the target is not relevant or not known at the call site), but not a {@code target}
 * without a {@code kind}.
 *
 * @param kind a short, human-readable description of what the expression represents (e.g. {@code
 *     "condition expression"}), or {@code null} if not labeled
 * @param target a short, human-readable description of the specific element the expression belongs
 *     to (e.g. {@code "sequence flow 's2'"}), or {@code null} if not applicable; must be {@code
 *     null} if {@code kind} is {@code null}
 */
@NullMarked
public record ExpressionLabel(@Nullable String kind, @Nullable String target) {

  /** A label that adds no additional context to the failure message. */
  public static final ExpressionLabel NONE = new ExpressionLabel(null, null);

  public ExpressionLabel {
    if (kind == null && target != null) {
      throw new IllegalArgumentException(
          "Expected 'target' to be null when 'kind' is null, but 'target' was '%s'"
              .formatted(target));
    }
  }

  /** Labels an expression as the script expression of a script task. */
  public static ExpressionLabel scriptExpression(final DirectBuffer scriptTaskId) {
    return new ExpressionLabel(
        "script expression", "script task '%s'".formatted(BufferUtil.bufferAsString(scriptTaskId)));
  }

  /** Labels an expression as the input collection expression of a multi-instance activity. */
  public static ExpressionLabel multiInstanceInputCollectionExpression(
      final DirectBuffer activityId) {
    return new ExpressionLabel("input collection expression", multiInstanceActivity(activityId));
  }

  /** Labels an expression as the output element expression of a multi-instance activity. */
  public static ExpressionLabel multiInstanceOutputElementExpression(
      final DirectBuffer activityId) {
    return new ExpressionLabel("output element expression", multiInstanceActivity(activityId));
  }

  /** Labels an expression as the completion condition expression of a multi-instance activity. */
  public static ExpressionLabel multiInstanceCompletionConditionExpression(
      final DirectBuffer activityId) {
    return new ExpressionLabel(
        "completion condition expression", multiInstanceActivity(activityId));
  }

  /** Labels an expression as the active elements collection expression of an ad-hoc sub-process. */
  public static ExpressionLabel adHocActiveElementsCollectionExpression(
      final DirectBuffer adHocSubProcessId) {
    return new ExpressionLabel(
        "active elements collection expression", adHocSubProcess(adHocSubProcessId));
  }

  /** Labels an expression as the output element expression of an ad-hoc sub-process. */
  public static ExpressionLabel adHocOutputElementExpression(final DirectBuffer adHocSubProcessId) {
    return new ExpressionLabel("output element expression", adHocSubProcess(adHocSubProcessId));
  }

  /** Labels an expression as the completion condition expression of an ad-hoc sub-process. */
  public static ExpressionLabel adHocCompletionConditionExpression(
      final DirectBuffer adHocSubProcessId) {
    return new ExpressionLabel(
        "completion condition expression", adHocSubProcess(adHocSubProcessId));
  }

  /**
   * Labels an expression as the condition expression of a sequence flow, e.g. for the gateway
   * failure message "Expected result of the condition expression '...' of sequence flow 's2' to be
   * 'BOOLEAN', but was '...'.".
   *
   * @param sequenceFlowId the id of the sequence flow the condition expression belongs to
   * @return a label identifying the expression as the given sequence flow's condition expression
   */
  public static ExpressionLabel conditionExpression(final DirectBuffer sequenceFlowId) {
    return new ExpressionLabel(
        "condition expression",
        "sequence flow '%s'".formatted(BufferUtil.bufferAsString(sequenceFlowId)));
  }

  /** Labels an expression as the decision id expression of a business rule task. */
  public static ExpressionLabel decisionIdExpression(final DirectBuffer businessRuleTaskId) {
    return new ExpressionLabel("decision id expression", businessRuleTask(businessRuleTaskId));
  }

  /** Labels an expression as the version tag expression of a business rule task. */
  public static ExpressionLabel versionTagExpression(final DirectBuffer businessRuleTaskId) {
    return new ExpressionLabel("version tag expression", businessRuleTask(businessRuleTaskId));
  }

  /**
   * Labels an expression as the message name expression of a message catch element. The element is
   * not always an event (e.g. a receive task), so it is named "element".
   */
  public static ExpressionLabel messageNameExpression(final DirectBuffer elementId) {
    return new ExpressionLabel(
        "message name expression", "element '%s'".formatted(BufferUtil.bufferAsString(elementId)));
  }

  /** Labels an expression as the signal name expression of a throwing or catching event. */
  public static ExpressionLabel signalNameExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("signal name expression", event(eventId));
  }

  /** Labels an expression as the error code expression of an error end event. */
  public static ExpressionLabel errorCodeExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("error code expression", event(eventId));
  }

  /** Labels an expression as the escalation code expression of a throwing escalation event. */
  public static ExpressionLabel escalationCodeExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("escalation code expression", event(eventId));
  }

  /** Labels an expression as the duration expression of a timer event. */
  public static ExpressionLabel timerDurationExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("timer duration expression", event(eventId));
  }

  /** Labels an expression as the cycle expression of a timer event. */
  public static ExpressionLabel timerCycleExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("timer cycle expression", event(eventId));
  }

  /** Labels an expression as the date expression of a timer event. */
  public static ExpressionLabel timerDateExpression(final DirectBuffer eventId) {
    return new ExpressionLabel("timer date expression", event(eventId));
  }

  /** Labels an expression as the display name expression of a user task. */
  public static ExpressionLabel displayNameExpression(final DirectBuffer userTaskId) {
    return new ExpressionLabel("display name expression", userTask(userTaskId));
  }

  /** Labels an expression as the due date expression of a user task. */
  public static ExpressionLabel dueDateExpression(final DirectBuffer userTaskId) {
    return new ExpressionLabel("due date expression", userTask(userTaskId));
  }

  /** Labels an expression as the follow-up date expression of a user task. */
  public static ExpressionLabel followUpDateExpression(final DirectBuffer userTaskId) {
    return new ExpressionLabel("follow-up date expression", userTask(userTaskId));
  }

  /**
   * Labels an expression as the source expression of an input mapping. Pass the mapping's target
   * path to name the variable it writes to, or {@code null} when the failing expression combines
   * several mappings and no single target is known.
   */
  public static ExpressionLabel inputMappingExpression(final @Nullable List<String> targetPath) {
    return new ExpressionLabel(
        "input mapping expression", targetPath == null ? null : mappingTarget(targetPath));
  }

  /**
   * Labels an expression as the source expression of an output mapping. Pass the mapping's target
   * path to name the variable it writes to, or {@code null} when the failing expression combines
   * several mappings and no single target is known.
   */
  public static ExpressionLabel outputMappingExpression(final @Nullable List<String> targetPath) {
    return new ExpressionLabel(
        "output mapping expression", targetPath == null ? null : mappingTarget(targetPath));
  }

  private static String mappingTarget(final List<String> targetPath) {
    return "target variable '%s'".formatted(String.join(".", targetPath));
  }

  private static String businessRuleTask(final DirectBuffer businessRuleTaskId) {
    return "business rule task '%s'".formatted(BufferUtil.bufferAsString(businessRuleTaskId));
  }

  private static String userTask(final DirectBuffer userTaskId) {
    return "user task '%s'".formatted(BufferUtil.bufferAsString(userTaskId));
  }

  private static String multiInstanceActivity(final DirectBuffer activityId) {
    return "multi-instance activity '%s'".formatted(BufferUtil.bufferAsString(activityId));
  }

  private static String adHocSubProcess(final DirectBuffer adHocSubProcessId) {
    return "ad-hoc sub-process '%s'".formatted(BufferUtil.bufferAsString(adHocSubProcessId));
  }

  private static String event(final DirectBuffer eventId) {
    return "event '%s'".formatted(BufferUtil.bufferAsString(eventId));
  }

  /**
   * @return {@code true} if this label has a {@code kind} and should be used to add context to a
   *     failure message, {@code false} if it is {@link #NONE}
   */
  boolean hasKind() {
    return kind != null;
  }

  /**
   * @return the target description prefixed with a leading space (e.g. {@code " of sequence flow
   *     's2'"}), or an empty string if no target is present
   */
  String describeTarget() {
    return target == null ? "" : " of %s".formatted(target);
  }

  /**
   * Labels an expression as the correlation key expression of a message catch element. The element
   * is not always an event (e.g. a receive task), so it is named "element".
   */
  public static ExpressionLabel correlationKeyExpression(final DirectBuffer elementId) {
    return new ExpressionLabel(
        "correlation key expression",
        "element '%s'".formatted(BufferUtil.bufferAsString(elementId)));
  }
}
