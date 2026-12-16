/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.container;

import static io.camunda.zeebe.model.bpmn.impl.ZeebeConstants.AD_HOC_SUB_PROCESS_ELEMENTS;

import io.camunda.zeebe.el.Expression;
import io.camunda.zeebe.engine.processing.adhocsubprocess.AdHocSubProcessUtils;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContainerProcessor;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.bpmn.behavior.AdHocSubProcessOutputCollectionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnAdHocSubProcessBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnCompensationSubscriptionBehaviour;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnEventSubscriptionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnIncidentBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnVariableMappingBehavior;
import io.camunda.zeebe.engine.processing.cases.CaseBehavior;
import io.camunda.zeebe.engine.processing.common.ExpressionLabel;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableAdHocSubProcess;
import io.camunda.zeebe.model.bpmn.instance.zeebe.ZeebeAdHocImplementationType;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class AdHocSubProcessProcessor
    implements BpmnElementContainerProcessor<ExecutableAdHocSubProcess> {

  private static final DirectBuffer AD_HOC_SUB_PROCESS_ELEMENTS_VARIABLE_NAME =
      BufferUtil.wrapString(AD_HOC_SUB_PROCESS_ELEMENTS);

  private final VariableSourceRecord metadataSource =
      new VariableSourceRecord().setType(VariableOperationType.AD_HOC_SUB_PROCESS_METADATA);

  private final BpmnStateBehavior stateBehavior;
  private final BpmnStateTransitionBehavior stateTransitionBehavior;
  private final BpmnVariableMappingBehavior variableMappingBehavior;
  private final BpmnEventSubscriptionBehavior eventSubscriptionBehavior;
  private final BpmnJobBehavior jobBehavior;
  private final BpmnIncidentBehavior incidentBehavior;
  private final ExpressionProcessor expressionProcessor;
  private final BpmnCompensationSubscriptionBehaviour compensationSubscriptionBehaviour;
  private final BpmnAdHocSubProcessBehavior adHocSubProcessBehavior;
  private final CaseBehavior caseBehavior;

  private final EnumMap<ZeebeAdHocImplementationType, AdHocSubProcessBehavior>
      adHocSubProcessBehaviors =
          new EnumMap<>(
              Map.ofEntries(
                  Map.entry(ZeebeAdHocImplementationType.BPMN, new BpmnBehavior()),
                  Map.entry(ZeebeAdHocImplementationType.JOB_WORKER, new JobWorkerBehavior())));
  private final AdHocSubProcessOutputCollectionBehavior adHocSubProcessOutputCollectionBehavior;

  public AdHocSubProcessProcessor(
      final BpmnBehaviors bpmnBehaviors,
      final BpmnStateTransitionBehavior stateTransitionBehavior) {
    stateBehavior = bpmnBehaviors.stateBehavior();
    variableMappingBehavior = bpmnBehaviors.variableMappingBehavior();
    eventSubscriptionBehavior = bpmnBehaviors.eventSubscriptionBehavior();
    jobBehavior = bpmnBehaviors.jobBehavior();
    incidentBehavior = bpmnBehaviors.incidentBehavior();
    expressionProcessor = bpmnBehaviors.expressionProcessor();
    compensationSubscriptionBehaviour = bpmnBehaviors.compensationSubscriptionBehaviour();
    this.stateTransitionBehavior = stateTransitionBehavior;
    adHocSubProcessBehavior = bpmnBehaviors.adHocSubProcessBehavior();
    caseBehavior = bpmnBehaviors.caseBehavior();
    adHocSubProcessOutputCollectionBehavior =
        new AdHocSubProcessOutputCollectionBehavior(stateBehavior);
  }

  @Override
  public Class<ExecutableAdHocSubProcess> getType() {
    return ExecutableAdHocSubProcess.class;
  }

  @Override
  public Either<Failure, ?> onActivate(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
    stateBehavior.setLocalVariable(
        context,
        AD_HOC_SUB_PROCESS_ELEMENTS_VARIABLE_NAME,
        element.getAdHocActivitiesMetadata(),
        metadataSource(element, context));

    element
        .getOutputCollection()
        .ifPresent(
            outputCollectionVariableName ->
                adHocSubProcessOutputCollectionBehavior.initializeOutputCollection(
                    context, outputCollectionVariableName));
    return variableMappingBehavior.applyInputMappings(context, element);
  }

  /**
   * The causing element of the metadata is the ad-hoc sub-process instance. The returned record is
   * reused by the next call, so write the variable before you call again.
   */
  private VariableSourceRecord metadataSource(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
    return metadataSource
        .setElementInstanceKey(context.getElementInstanceKey())
        .setElementId(element.getId());
  }

  @Override
  public Either<Failure, ?> finalizeActivation(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
    return behaviorFor(element).finalizeActivation(element, context);
  }

  @Override
  public Either<Failure, ?> onComplete(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
    element
        .getOutputCollection()
        .ifPresent(
            variableName ->
                adHocSubProcessOutputCollectionBehavior.propagateOutputCollection(
                    context, variableName));

    return variableMappingBehavior
        .applyOutputMappings(context, element)
        .thenDo(ok -> eventSubscriptionBehavior.unsubscribeFromEvents(context));
  }

  @Override
  public Either<Failure, ?> finalizeCompletion(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
    compensationSubscriptionBehaviour.createCompensationSubscription(element, context);
    return stateTransitionBehavior
        .transitionToCompleted(element, context)
        .thenDo(
            completed -> {
              caseBehavior.completeStageIfMarked(element, completed.getRecordValue());
              compensationSubscriptionBehaviour.completeCompensationHandler(completed);
              stateTransitionBehavior
                  .executeRuntimeInstructions(element, completed)
                  .ifRight(
                      notInterrupted ->
                          stateTransitionBehavior.takeOutgoingSequenceFlows(element, completed));
            });
  }

  @Override
  public TransitionOutcome onTerminate(
      final ExecutableAdHocSubProcess element, final BpmnElementContext terminating) {

    if (element.hasExecutionListeners()
        || element.getImplementationType() == ZeebeAdHocImplementationType.JOB_WORKER) {
      jobBehavior.cancelJob(terminating);
    }
    eventSubscriptionBehavior.unsubscribeFromEvents(terminating);
    incidentBehavior.resolveIncidents(terminating);
    compensationSubscriptionBehaviour.deleteSubscriptionsOfSubprocess(terminating);

    final boolean noActiveChildInstances =
        stateTransitionBehavior.terminateChildInstances(terminating);
    if (noActiveChildInstances) {
      terminate(element, terminating);
    }
    return TransitionOutcome.CONTINUE;
  }

  @Override
  public void finalizeTermination(
      final ExecutableAdHocSubProcess element, final BpmnElementContext terminated) {
    stateTransitionBehavior.executeRuntimeInstructions(element, terminated);
  }

  private AdHocSubProcessBehavior behaviorFor(final ExecutableAdHocSubProcess adHocSubProcess) {
    return Objects.requireNonNull(
        adHocSubProcessBehaviors.get(adHocSubProcess.getImplementationType()));
  }

  private void terminate(
      final ExecutableAdHocSubProcess element, final BpmnElementContext context) {

    final var flowScopeInstance = stateBehavior.getFlowScopeInstance(context);

    eventSubscriptionBehavior
        .findEventTrigger(context)
        .filter(eventTrigger -> flowScopeInstance.isActive() && !flowScopeInstance.isInterrupted())
        .ifPresentOrElse(
            eventTrigger -> {
              final var terminated =
                  stateTransitionBehavior.transitionToTerminated(context, element.getEventType());
              caseBehavior.terminateStageIfMarked(element, terminated.getRecordValue());

              eventSubscriptionBehavior.activateTriggeredEvent(
                  terminated.getElementInstanceKey(),
                  terminated.getFlowScopeKey(),
                  eventTrigger,
                  terminated);
            },
            () -> {
              final var terminated =
                  stateTransitionBehavior.transitionToTerminated(context, element.getEventType());
              caseBehavior.terminateStageIfMarked(element, terminated.getRecordValue());

              stateTransitionBehavior.onElementTerminated(element, terminated);
            });
  }

  private Either<Failure, List<String>> readActivateElementsCollection(
      final ExecutableAdHocSubProcess adHocSubProcess, final BpmnElementContext context) {
    final Expression activeElementsCollection = adHocSubProcess.getActiveElementsCollection();
    if (activeElementsCollection == null) {
      // The expression is not defined. No elements to activate.
      return Either.right(Collections.emptyList());

    } else {
      return expressionProcessor
          .evaluateArrayOfStringsExpression(
              activeElementsCollection,
              context.getElementInstanceKey(),
              context.getTenantId(),
              ExpressionLabel.adHocActiveElementsCollectionExpression(adHocSubProcess.getId()))
          .flatMap(
              elements ->
                  AdHocSubProcessUtils.validateActivateElementsExistInAdHocSubProcess(
                          context.getElementInstanceKey(), adHocSubProcess, elements)
                      .mapLeft(
                          rejection ->
                              new Failure(
                                  rejection.reason(),
                                  ErrorType.EXTRACT_VALUE_ERROR,
                                  context.getElementInstanceKey())));
    }
  }

  private void activateElements(
      final ExecutableAdHocSubProcess element,
      final BpmnElementContext context,
      final List<String> elementsToActivate) {

    elementsToActivate.forEach(
        elementToActivate ->
            adHocSubProcessBehavior.activateElement(context, element, elementToActivate));
  }

  @Override
  public Either<Failure, ?> beforeExecutionPathCompleted(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final BpmnElementContext childContext) {
    return adHocSubProcess
        .getOutputCollection()
        .<Either<Failure, ?>>map(
            outputCollectionVariableName ->
                updateOutputCollection(
                    adHocSubProcess,
                    outputCollectionVariableName,
                    adHocSubProcessContext,
                    childContext))
        .orElse(Either.rightVoid())
        .flatMap(
            ok ->
                behaviorFor(adHocSubProcess)
                    .beforeExecutionPathCompleted(
                        adHocSubProcess, adHocSubProcessContext, childContext));
  }

  @Override
  public void afterExecutionPathCompleted(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final BpmnElementContext childContext,
      final Boolean satisfiesCompletionCondition) {
    behaviorFor(adHocSubProcess)
        .afterExecutionPathCompleted(
            adHocSubProcess, adHocSubProcessContext, childContext, satisfiesCompletionCondition);
  }

  @Override
  public void onChildTerminated(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final BpmnElementContext childContext) {
    if (adHocSubProcessContext.getIntent() == ProcessInstanceIntent.ELEMENT_TERMINATING) {
      // child termination is initiated in onTerminate
      // terminate ad-hoc sub-process as soon as all child instances have been terminated
      if (stateBehavior.canBeTerminated(childContext)) {
        terminate(adHocSubProcess, adHocSubProcessContext);
      }
    } else if (stateBehavior.canBeCompleted(childContext)) {
      // complete the ad-hoc sub-process because its completion condition was met previously and
      // all remaining child instances were terminated.
      stateTransitionBehavior.completeElement(adHocSubProcessContext);
    }
  }

  private Either<Failure, ?> updateOutputCollection(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final DirectBuffer outputCollectionVariableName,
      final BpmnElementContext adHocSubProcessContext,
      final BpmnElementContext childContext) {

    final var outputElementOptional = adHocSubProcess.getOutputElement();
    if (outputElementOptional.isEmpty()) {
      return Either.left(
          new Failure(
              "Expected an expression for the output element of the ad-hoc sub-process, but none was provided.",
              ErrorType.EXTRACT_VALUE_ERROR));
    }

    final Expression outputElementExpression = outputElementOptional.get();
    return expressionProcessor
        .evaluateAnyExpressionToBuffer(
            outputElementExpression,
            childContext.getElementInstanceKey(),
            childContext.getTenantId(),
            ExpressionLabel.adHocOutputElementExpression(adHocSubProcess.getId()))
        .flatMap(
            outputElementValue ->
                adHocSubProcessOutputCollectionBehavior.appendToOutputCollection(
                    adHocSubProcessContext, outputCollectionVariableName, outputElementValue));
  }

  private interface AdHocSubProcessBehavior {

    Either<Failure, ?> finalizeActivation(
        final ExecutableAdHocSubProcess element, final BpmnElementContext context);

    Either<Failure, ?> beforeExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext);

    void afterExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext,
        final Boolean satisfiesCompletionCondition);
  }

  private final class BpmnBehavior implements AdHocSubProcessBehavior {

    @Override
    public Either<Failure, ?> finalizeActivation(
        final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
      return readActivateElementsCollection(element, context)
          .flatMap(
              elementsToActivate ->
                  eventSubscriptionBehavior
                      .subscribeToEvents(element, context)
                      .map(ok -> elementsToActivate))
          .thenDo(
              elementsToActivate -> {
                final var activated =
                    stateTransitionBehavior.transitionToActivated(context, element.getEventType());
                caseBehavior.activateStageIfMarked(element, activated.getRecordValue());

                activateElements(element, activated, elementsToActivate);
              });
    }

    @Override
    public Either<Failure, ?> beforeExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext) {
      final Expression completionConditionExpression = adHocSubProcess.getCompletionCondition();
      if (completionConditionExpression == null) {
        return Either.rightVoid();
      }

      return expressionProcessor
          .evaluateBooleanExpression(
              completionConditionExpression,
              adHocSubProcessContext.getElementInstanceKey(),
              adHocSubProcessContext.getTenantId(),
              ExpressionLabel.adHocCompletionConditionExpression(adHocSubProcess.getId()))
          // the incident is raised for the completing child: drop the evaluation's scope key
          // (the ad-hoc sub-process) so the incident keeps the child's scope
          .mapLeft(failure -> new Failure(failure.getMessage(), ErrorType.EXTRACT_VALUE_ERROR));
    }

    @Override
    public void afterExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext,
        final Boolean satisfiesCompletionCondition) {
      if (satisfiesCompletionCondition == null) {
        // completion condition is not set - complete the ad-hoc sub-process if possible (no other
        // activity is active), otherwise skip completion as the same block will be evaluated when
        // the next activity is completed
        if (stateBehavior.canBeCompleted(childContext)) {
          stateTransitionBehavior.completeElement(adHocSubProcessContext);
        }

        return;
      }

      if (satisfiesCompletionCondition) {
        adHocSubProcessBehavior.completionConditionFulfilled(
            adHocSubProcessContext, adHocSubProcess.isCancelRemainingInstances());
      }
    }
  }

  private final class JobWorkerBehavior implements AdHocSubProcessBehavior {

    @Override
    public Either<Failure, ?> finalizeActivation(
        final ExecutableAdHocSubProcess element, final BpmnElementContext context) {
      return jobBehavior
          .evaluateJobExpressions(element.getJobWorkerProperties(), context)
          .flatMap(j -> eventSubscriptionBehavior.subscribeToEvents(element, context).map(ok -> j))
          .thenDo(
              jobProperties -> {
                jobBehavior.createNewAdHocSubProcessJob(context, element, jobProperties);
                final var activated =
                    stateTransitionBehavior.transitionToActivated(context, element.getEventType());
                caseBehavior.activateStageIfMarked(element, activated.getRecordValue());
              });
    }

    @Override
    public Either<Failure, ?> beforeExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext) {
      return SUCCESS;
    }

    @Override
    public void afterExecutionPathCompleted(
        final ExecutableAdHocSubProcess adHocSubProcess,
        final BpmnElementContext adHocSubProcessContext,
        final BpmnElementContext childContext,
        final Boolean satisfiesCompletionCondition) {
      // There should only be 1 active Job for the ad-hoc sub-process. We should cancel any active
      // job before creating the new one.
      jobBehavior.cancelJob(adHocSubProcessContext);

      final var adHocSubProcessInstance =
          stateBehavior.getElementInstance(adHocSubProcessContext.getElementInstanceKey());
      if (adHocSubProcessInstance.isCompletionConditionFulfilled()) {
        adHocSubProcessBehavior.completionConditionFulfilled(
            adHocSubProcessContext,
            adHocSubProcess.isCancelRemainingInstances(),
            adHocSubProcessInstance);
      } else {
        // If the completion is fulfilled we should not create a new job. The ad-hoc sub-process
        // will be completed soon.
        jobBehavior
            .evaluateJobExpressions(
                adHocSubProcess.getJobWorkerProperties(), adHocSubProcessContext)
            .thenDo(
                jobProperties ->
                    jobBehavior.createNewAdHocSubProcessJob(
                        adHocSubProcessContext, adHocSubProcess, jobProperties));
      }
    }
  }
}
