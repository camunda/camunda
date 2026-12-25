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
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableActivity;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableExclusiveGateway;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableSequenceFlow;
import io.camunda.zeebe.engine.state.immutable.IncidentState;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableElementInstanceState;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Map;
import java.util.function.BooleanSupplier;
import org.agrona.DirectBuffer;

/**
 * Detects unintended tight loops in a BPMN process by counting how many times each element is
 * activated within a single process instance. When the count exceeds the configured threshold a
 * {@link Failure} with {@link ErrorType#EXECUTION_LIMIT_EXCEEDED} is returned, raising an incident
 * that halts the loop.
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

  private static final String ACTIVATION_COUNT_EXCEEDED =
      // The activation count stays last: Operate groups incidents by message, so the part before
      // it must not vary between instances or breaches.
      "Expected to activate element '%s' at most %d times, but it was activated %d times.";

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

  public boolean canDeferExclusiveGatewayBreach(final ExecutableExclusiveGateway gateway) {
    return !maxActivationsByType.containsKey(BpmnElementType.EXCLUSIVE_GATEWAY)
        && !gateway.hasExecutionListeners();
  }

  public boolean isSelectedActivityDueToBreach(
      final BpmnElementContext context, final ExecutableSequenceFlow flow) {
    if (!(flow.getTarget() instanceof final ExecutableActivity activity)) {
      return false;
    }
    final var processInstanceKey = context.getProcessInstanceKey();
    final int max;
    final long nextActivityCount;
    final long lastBreach;
    if (activity instanceof final ExecutableMultiInstanceBody body) {
      // Only an empty body can breach on the body itself; it uses its own counter and marker.
      max =
          isMultiInstanceDetectionEnabled()
              ? resolveMaxActivations(body.getInnerActivity().getElementType())
              : 0;
      nextActivityCount =
          elementInstanceState.getMultiInstanceBodyActivationCounter(
                  processInstanceKey, activity.getId())
              + 1;
      lastBreach =
          elementInstanceState.getLastEmptyMultiInstanceBodyBreach(
              processInstanceKey, activity.getId());
    } else {
      max = resolveMaxActivations(activity.getElementType());
      nextActivityCount =
          elementInstanceState.getElementActivationCounter(processInstanceKey, activity.getId())
              + 1;
      lastBreach =
          elementInstanceState.getLastElementActivationBreach(processInstanceKey, activity.getId());
    }
    if (max <= 0) {
      return false;
    }

    // The routing gateway can be one activation ahead. Give the activity that activation only
    // when it is due to breach; if it is not reached, the gateway cannot defer again at this count.
    return nextActivityCount > max
        && nextActivityCount
            == elementInstanceState.getElementActivationCounter(
                processInstanceKey, context.getElementId())
        && isDue(
            processInstanceKey,
            BufferUtil.bufferAsString(activity.getId()),
            nextActivityCount,
            lastBreach)
        && !hasUnresolvedBreach(
            processInstanceKey, BufferUtil.bufferAsString(context.getElementId()));
  }

  /**
   * Checks a multi-instance body activation whose input collection is empty. Such a body creates no
   * children, so its children's counter never moves and a loop through it would go undetected. Body
   * activations are therefore counted separately and, once beyond the inner activity's threshold,
   * the first empty activation raises an incident. Subsequent breaches are throttled from the last
   * actual body incident, not from an activation with a non-empty collection.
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
    final var processInstanceKey = bodyContext.getProcessInstanceKey();
    final var elementId = BufferUtil.bufferAsString(bodyContext.getElementId());
    final var lastBreach =
        elementInstanceState.getLastEmptyMultiInstanceBodyBreach(
            processInstanceKey, bodyContext.getElementId());
    if (!isDue(processInstanceKey, elementId, activationCount, lastBreach)) {
      return Either.right(null);
    }
    return activationFailure(elementId, max, activationCount);
  }

  private Either<Failure, Void> checkBreach(
      final BpmnElementContext context, final long activationCount, final int max) {
    if (!shouldRaiseIncident(
        context.getProcessInstanceKey(), context.getElementId(), activationCount)) {
      return Either.right(null);
    }

    return activationFailure(
        BufferUtil.bufferAsString(context.getElementId()), max, activationCount);
  }

  private static Either<Failure, Void> activationFailure(
      final String elementId, final int max, final long activationCount) {
    final var message = ACTIVATION_COUNT_EXCEEDED.formatted(elementId, max, activationCount);
    return Either.left(new Failure(message, ErrorType.EXECUTION_LIMIT_EXCEEDED));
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
    return activationCount
            == elementInstanceState.getLastElementActivationBreach(
                body.getProcessInstanceKey(), body.getElementIdBuffer())
        || hasUnresolvedBreach(body.getProcessInstanceKey(), body.getElementId());
  }

  /**
   * Returns whether an instance of the element in the process instance still holds an unresolved
   * loop-detection incident. While such a breach is unresolved, no new cooldown budget is granted,
   * so concurrent tokens reproducing the loop are each stopped instead of passing between the
   * cooldown breach points.
   *
   * <p>Only runs once the element is beyond its threshold and reads only the incident index.
   */
  private boolean hasUnresolvedBreach(final long processInstanceKey, final String elementId) {
    return incidentState.hasUnresolvedLoopDetectionIncident(processInstanceKey, elementId);
  }

  private boolean shouldRaiseIncident(
      final long processInstanceKey, final DirectBuffer elementId, final long activationCount) {
    return isDue(
        processInstanceKey,
        BufferUtil.bufferAsString(elementId),
        activationCount,
        elementInstanceState.getLastElementActivationBreach(processInstanceKey, elementId));
  }

  private boolean isDue(
      final long processInstanceKey,
      final String elementId,
      final long activationCount,
      final long lastBreach) {
    return retryCooldown <= 1
        || lastBreach <= 0
        || activationCount - lastBreach >= retryCooldown
        || hasUnresolvedBreach(processInstanceKey, elementId);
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
