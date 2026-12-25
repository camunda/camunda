/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.function.BooleanSupplier;

/**
 * Detects unintended tight loops in a BPMN process by counting how many times each element is
 * activated within a single process instance. When the count exceeds the configured threshold a
 * {@link Failure} with {@link ErrorType#CONDITION_ERROR} is returned, raising an incident that
 * halts the loop.
 *
 * <p>The threshold can be overridden per {@link BpmnElementType}; a value of {@code 0} disables
 * detection for that type. Multi-instance children accumulate the count on the shared element-id
 * counter and are checked individually via {@link #checkMultiInstanceChildActivationThreshold}. The
 * activation batch of a parallel multi-instance body ends right after the child that raised an
 * incident (see {@link #didLastChildActivationRaiseIncident}), so beyond the threshold each batch
 * activates at most {@code retryCooldown} children and a runaway collection raises one incident per
 * batch.
 *
 * <p>The cooldown is only granted once the previous breach of the element was resolved: while an
 * instance of the element still holds an unresolved condition incident, every activation beyond the
 * threshold raises an incident.
 */
public final class BpmnLoopDetectionBehavior {

  private static final String CONDITION_ERROR_ACTIVATION_COUNT_EXCEEDED =
      "Expected to activate element '%s' in process instance '%d', but the element has already"
          + " been activated %d times, exceeding the maximum activation threshold of %d.";

  private final MutableElementInstanceState elementInstanceState;
  private final IncidentState incidentState;
  private final int maxActivations;
  private final Map<BpmnElementType, Integer> maxActivationsByType;
  private final int retryCooldown;

  public BpmnLoopDetectionBehavior(
      final MutableElementInstanceState elementInstanceState,
      final IncidentState incidentState,
      final int maxActivations,
      final Map<BpmnElementType, Integer> maxActivationsByType,
      final int retryCooldown) {
    this.elementInstanceState = elementInstanceState;
    this.incidentState = incidentState;
    this.maxActivations = maxActivations;
    this.maxActivationsByType = Map.copyOf(maxActivationsByType);
    this.retryCooldown = retryCooldown;
  }

  /**
   * Checks whether the activation count for the element has exceeded the configured threshold. The
   * counter is incremented by {@code ProcessInstanceElementActivatingV4Applier} before this check
   * runs, so it already reflects the current activation. A {@link Failure} is raised on the first
   * activation beyond the threshold and then every {@code retryCooldown} activations after that.
   *
   * @param context the context of the element that is being activated
   * @return {@code Either.right(null)} when within bounds, or {@code Either.left} with a {@link
   *     Failure} when the threshold is exceeded
   */
  public Either<Failure, Void> checkActivationThreshold(final BpmnElementContext context) {
    final int max = resolveMaxActivations(context.getBpmnElementType());
    if (max <= 0) {
      // Loop detection is disabled for this element type.
      return Either.right(null);
    }

    // The counter was already incremented by ProcessInstanceElementActivatingV4Applier when the
    // ELEMENT_ACTIVATING event was applied (during transitionToActivating, before this check runs),
    // so it already reflects the current activation.
    final long activationCount =
        elementInstanceState.getElementActivationCounter(
            context.getProcessInstanceKey(), context.getElementId());

    if (activationCount <= max) {
      return Either.right(null);
    }
    return checkBreach(context, activationCount, max);
  }

  /**
   * Checks a multi-instance body activation whose input collection is empty. Such a body creates no
   * children, so its children's counter never moves and a loop through it would go undetected. Body
   * activations are therefore counted separately and, once beyond the inner activity's threshold,
   * an activation with an empty collection is checked like a regular activation. A non-empty
   * collection is left to the children's own checks, so nothing is counted twice.
   *
   * @param bodyContext the context of the multi-instance body that is being activated
   * @param innerElementType the {@link BpmnElementType} of the inner activity
   * @param isInputCollectionEmpty evaluated only once the body is beyond the threshold
   * @return {@code Either.right(null)} when within bounds, or {@code Either.left} with a {@link
   *     Failure} when the threshold is exceeded
   */
  public Either<Failure, Void> checkEmptyMultiInstanceBodyActivationThreshold(
      final BpmnElementContext bodyContext,
      final BpmnElementType innerElementType,
      final BooleanSupplier isInputCollectionEmpty) {
    if (!isMultiInstanceDetectionEnabled()) {
      return Either.right(null);
    }
    final int max = resolveMaxActivations(innerElementType);
    if (max <= 0) {
      return Either.right(null);
    }
    final long activationCount =
        elementInstanceState.getMultiInstanceBodyActivationCounter(
            bodyContext.getProcessInstanceKey(), bodyContext.getElementId());
    if (activationCount <= max || !isInputCollectionEmpty.getAsBoolean()) {
      return Either.right(null);
    }
    return checkBreach(bodyContext, activationCount, max);
  }

  private Either<Failure, Void> checkBreach(
      final BpmnElementContext context, final long activationCount, final int max) {
    // The incident always fires on the first activation beyond the threshold and is then throttled
    // to every retryCooldown activations after that (see shouldRaiseIncident), but only once the
    // previous breach of this element was resolved.
    final String elementId = BufferUtil.bufferAsString(context.getElementId());
    final long activationsBeyondThreshold = activationCount - max;
    if (!shouldRaiseIncident(activationsBeyondThreshold)
        && !hasUnresolvedBreach(context.getProcessInstanceKey(), elementId)) {
      return Either.right(null);
    }

    final String message =
        CONDITION_ERROR_ACTIVATION_COUNT_EXCEEDED.formatted(
            elementId, context.getProcessInstanceKey(), activationCount, max);
    return Either.left(new Failure(message, ErrorType.CONDITION_ERROR));
  }

  /**
   * Runs the activation-threshold check for a child of a multi-instance body. Multi-instance
   * children participate in loop detection only when detection is enabled for the {@code
   * MULTI_INSTANCE_BODY} type, so disabling the body type also disables its children. The child is
   * the inner activity, so the threshold and the retry-cooldown throttling are resolved against the
   * child's own element type by delegating to {@link #checkActivationThreshold}.
   *
   * @param childContext the context of the multi-instance child being activated
   * @return {@code Either.right(null)} when within bounds, or {@code Either.left} with a {@link
   *     Failure} when the threshold is exceeded
   */
  public Either<Failure, Void> checkMultiInstanceChildActivationThreshold(
      final BpmnElementContext childContext) {
    if (!isMultiInstanceDetectionEnabled()) {
      // Loop detection is disabled for the multi-instance body, so its children are not checked.
      return Either.right(null);
    }
    return checkActivationThreshold(childContext);
  }

  /**
   * Returns whether the most recent child activation of the given multi-instance body raised a
   * loop-detection incident. Mirrors the gating of {@link
   * #checkMultiInstanceChildActivationThreshold}.
   *
   * <p>The decision uses the body's own {@link ElementInstance#getLastChildActivationCount()
   * snapshot} of the shared activation counter rather than the counter itself. Other body instances
   * of the same element (nested or concurrent multi-instances, loop re-entries) keep moving the
   * shared counter, so reading it later would not reflect this body's child. Only the activation
   * batch uses this to decide whether to end; the decision is then persisted on the body, so
   * resuming the batch doesn't re-evaluate it.
   *
   * @param multiInstanceBody the multi-instance body whose latest child activation is inspected
   * @param innerElementType the {@link BpmnElementType} of the inner (child) activity
   * @return {@code true} if the body's latest child activation raised an incident
   */
  public boolean didLastChildActivationRaiseIncident(
      final ElementInstance multiInstanceBody, final BpmnElementType innerElementType) {
    if (!isMultiInstanceDetectionEnabled()) {
      return false;
    }
    final int max = resolveMaxActivations(innerElementType);
    final long activationCount = multiInstanceBody.getLastChildActivationCount();
    if (max <= 0 || activationCount <= max) {
      return false;
    }
    final var body = multiInstanceBody.getValue();
    return shouldRaiseIncident(activationCount - max)
        || hasUnresolvedBreach(body.getProcessInstanceKey(), body.getElementId());
  }

  /**
   * Returns whether an instance of the element in the process instance still holds an unresolved
   * condition incident, e.g. from an earlier threshold breach. While such a breach is unresolved,
   * no new cooldown budget is granted, so concurrent tokens reproducing the loop are each stopped
   * instead of passing between the cooldown breach points.
   *
   * <p>Only runs once the element is beyond its threshold. It reads the parent-child and incident
   * column families only, so element instances read by the caller remain valid.
   */
  private boolean hasUnresolvedBreach(final long processInstanceKey, final String elementId) {
    final var pendingScopes = new ArrayDeque<Long>();
    pendingScopes.push(processInstanceKey);
    while (!pendingScopes.isEmpty()) {
      final long scopeKey = pendingScopes.pop();
      if (scopeKey != processInstanceKey && isUnresolvedBreach(scopeKey, elementId)) {
        return true;
      }
      elementInstanceState.forEachChildKey(
          scopeKey,
          childKey -> {
            pendingScopes.push(childKey);
            return true;
          });
    }
    return false;
  }

  private boolean isUnresolvedBreach(final long elementInstanceKey, final String elementId) {
    final long incidentKey = incidentState.getProcessInstanceIncidentKey(elementInstanceKey);
    if (incidentKey == IncidentState.MISSING_INCIDENT) {
      return false;
    }
    final var incident = incidentState.getIncidentRecord(incidentKey);
    return incident != null
        && incident.getErrorType() == ErrorType.CONDITION_ERROR
        && elementId.equals(incident.getElementId());
  }

  /**
   * Decides whether an incident should be raised for this breach of the threshold. The incident is
   * always raised on the first breach so it is never skipped; after that, re-raising is throttled
   * to once every {@code retryCooldown} breaches. A {@code retryCooldown} of {@code 1} or less
   * disables throttling (every breach raises an incident) and avoids a divide-by-zero in the modulo
   * below.
   *
   * @param breachCount how many activations have occurred at or beyond the breach point, counting
   *     from {@code 1} for the first activation that breaches the threshold
   */
  private boolean shouldRaiseIncident(final long breachCount) {
    return retryCooldown <= 1 || (breachCount - 1) % retryCooldown == 0;
  }

  private boolean isMultiInstanceDetectionEnabled() {
    return maxActivationsByType.getOrDefault(BpmnElementType.MULTI_INSTANCE_BODY, 1) > 0;
  }

  /**
   * Resolves the effective maximum activation count for the given element type. Returns the
   * per-type override when configured, otherwise the global default. A value of {@code 0} means
   * loop detection is disabled for that type.
   */
  private int resolveMaxActivations(final BpmnElementType elementType) {
    final Integer override = maxActivationsByType.get(elementType);
    return override != null ? override : maxActivations;
  }
}
