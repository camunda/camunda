/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn;

import io.camunda.zeebe.engine.EngineConfiguration;
import io.camunda.zeebe.engine.Loggers;
import io.camunda.zeebe.engine.metrics.ProcessEngineMetrics;
import io.camunda.zeebe.engine.metrics.SuspensionMetrics;
import io.camunda.zeebe.engine.processing.ExcludeAuthorizationCheck;
import io.camunda.zeebe.engine.processing.bpmn.BpmnElementProcessor.TransitionOutcome;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnIncidentBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnJobBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnLoopDetectionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.LoopDetectionFilter;
import io.camunda.zeebe.engine.processing.bpmn.behavior.MultiInstanceInputCollectionBehavior;
import io.camunda.zeebe.engine.processing.common.EventTriggerBehavior;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.common.ValidationException;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableExclusiveGateway;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableFlowNode;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutionListener;
import io.camunda.zeebe.engine.processing.streamprocessor.SuspensionAware;
import io.camunda.zeebe.engine.processing.streamprocessor.TypedRecordProcessor;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.TypedRejectionWriter;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.Writers;
import io.camunda.zeebe.engine.processing.variable.VariableBehavior;
import io.camunda.zeebe.engine.state.immutable.EventScopeInstanceState;
import io.camunda.zeebe.engine.state.immutable.ProcessState;
import io.camunda.zeebe.engine.state.immutable.SuspensionState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.stream.api.records.ExceededBatchRecordSizeException;
import io.camunda.zeebe.stream.api.records.TypedRecord;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;

@NullMarked
@ExcludeAuthorizationCheck
public final class BpmnStreamProcessor
    implements TypedRecordProcessor<ProcessInstanceRecord>, SuspensionAware<ProcessInstanceRecord> {

  private static final Logger LOGGER = Loggers.PROCESS_PROCESSOR_LOGGER;

  private final BpmnElementContextImpl context = new BpmnElementContextImpl();

  private final ProcessState processState;
  private final BpmnElementProcessors processors;
  private final ProcessInstanceStateTransitionGuard stateTransitionGuard;
  private final BpmnStateTransitionBehavior stateTransitionBehavior;
  private final TypedRejectionWriter rejectionWriter;
  private final BpmnIncidentBehavior incidentBehavior;
  private final BpmnStateBehavior stateBehavior;
  private final BpmnJobBehavior jobBehavior;
  private final EventTriggerBehavior eventTriggerBehavior;
  private final VariableBehavior variableBehavior;
  private final EventScopeInstanceState eventScopeInstanceState;
  private final BpmnLoopDetectionBehavior loopDetectionBehavior;
  private final MultiInstanceInputCollectionBehavior inputCollectionBehavior;

  private final VariableSourceRecord listenerCompletionSource =
      new VariableSourceRecord().setType(VariableOperationType.EXECUTION_LISTENER_COMPLETION);

  public BpmnStreamProcessor(
      final BpmnBehaviors bpmnBehaviors,
      final MutableProcessingState processingState,
      final Writers writers,
      final ProcessEngineMetrics processEngineMetrics,
      final EngineConfiguration config,
      final SuspensionState suspensionState,
      final SuspensionMetrics suspensionMetrics) {
    processState = processingState.getProcessState();

    rejectionWriter = writers.rejection();
    incidentBehavior = bpmnBehaviors.incidentBehavior();
    stateTransitionGuard = bpmnBehaviors.stateTransitionGuard();
    stateTransitionBehavior =
        new BpmnStateTransitionBehavior(
            processingState.getKeyGenerator(),
            bpmnBehaviors.stateBehavior(),
            bpmnBehaviors.jobBehavior(),
            bpmnBehaviors.eventSubscriptionBehavior(),
            bpmnBehaviors.incidentBehavior(),
            bpmnBehaviors.inputCollectionBehavior(),
            bpmnBehaviors.userTaskBehavior(),
            processEngineMetrics,
            this::getContainerProcessor,
            writers);
    processors =
        new BpmnElementProcessors(
            bpmnBehaviors,
            stateTransitionBehavior,
            processingState.getAsyncRequestState(),
            config,
            suspensionState,
            suspensionMetrics,
            writers.state());
    stateBehavior = bpmnBehaviors.stateBehavior();
    jobBehavior = bpmnBehaviors.jobBehavior();
    eventTriggerBehavior = bpmnBehaviors.eventTriggerBehavior();
    variableBehavior = bpmnBehaviors.variableBehavior();
    eventScopeInstanceState = processingState.getEventScopeInstanceState();
    loopDetectionBehavior = bpmnBehaviors.loopDetectionBehavior();
    inputCollectionBehavior = bpmnBehaviors.inputCollectionBehavior();
  }

  public BpmnStateTransitionBehavior stateTransitionBehavior() {
    return stateTransitionBehavior;
  }

  private BpmnElementContainerProcessor<ExecutableFlowElement> getContainerProcessor(
      final BpmnElementType elementType) {
    return processors.getContainerProcessor(elementType);
  }

  @Override
  public void processRecord(final TypedRecord<ProcessInstanceRecord> record) {

    // initialize
    final var intent = (ProcessInstanceIntent) record.getIntent();
    final var recordValue = record.getValue();

    context.init(record.getKey(), recordValue, intent);

    final var bpmnElementType = recordValue.getBpmnElementType();
    final var processor = processors.getProcessor(bpmnElementType);
    final ExecutableFlowElement element = getElement(recordValue, processor);

    stateTransitionGuard
        .isValidStateTransition(context, element)
        .ifRightOrLeft(
            ok -> {
              LOGGER.trace("Process process instance event [context: {}]", context);
              processEvent(intent, processor, element);
            },
            violation -> {
              rejectionWriter.appendRejection(
                  record, RejectionType.INVALID_STATE, violation.getMessage());
              if (intent == ProcessInstanceIntent.ACTIVATE_ELEMENT) {
                final var flowScope = stateBehavior.getFlowScopeInstance(context);
                if (flowScope != null
                    && flowScope.getPendingChildActivationKey() == record.getKey()) {
                  stateTransitionBehavior.discardPendingChildActivation(flowScope);
                }
              }
            });
  }

  @Override
  public ProcessingError tryHandleError(
      final TypedRecord<ProcessInstanceRecord> command, final Throwable error) {
    if (error instanceof ExceededBatchRecordSizeException) {
      context.init(
          command.getKey(), command.getValue(), (ProcessInstanceIntent) command.getIntent());
      if (context.getBpmnElementType() != BpmnElementType.PROCESS) {
        // set element's state to what it was doing, this allows us to resolve the incident later
        final BpmnElementContext transitionedContext;
        transitionedContext =
            switch ((ProcessInstanceIntent) command.getIntent()) {
              case ACTIVATE_ELEMENT -> stateTransitionBehavior.transitionToActivating(context);
              case COMPLETE_ELEMENT -> stateTransitionBehavior.transitionToCompleting(context);
              case TERMINATE_ELEMENT -> stateTransitionBehavior.transitionToTerminating(context);
              // even though we don't know how to resolve this incident, we can still
              // raise it so the user can use modification to recover. The incident resolution
              // logic is smart enough to deal with this case. It will log an error due to
              // IllegalStateException.
              default -> context;
            };
        incidentBehavior.createIncident(
            new Failure(
                """
                    Expected to process element '%s', but exceeded MAX_MESSAGE_SIZE limitation. \
                    If you have large or many variables consider reducing these."""
                    .formatted(BufferUtil.bufferAsString(transitionedContext.getElementId())),
                ErrorType.MESSAGE_SIZE_EXCEEDED),
            transitionedContext);
        return ProcessingError.EXPECTED_ERROR;
      }
    }
    return ProcessingError.UNEXPECTED_ERROR;
  }

  @Override
  public SuspensionAction onSuspended(final TypedRecord<ProcessInstanceRecord> record) {
    // Termination must complete even on a suspended instance. Any other externally issued command
    // is rejected; internal forward-progress element events are buffered instead.
    return switch ((ProcessInstanceIntent) record.getIntent()) {
      case TERMINATE_ELEMENT, CONTINUE_TERMINATING_ELEMENT -> SuspensionAction.PROCESS;
      default -> SuspensionAware.bufferInternalOnly(record);
    };
  }

  @Override
  public SuspensionAction onResuming(final TypedRecord<ProcessInstanceRecord> record) {
    return switch ((ProcessInstanceIntent) record.getIntent()) {
      case TERMINATE_ELEMENT, CONTINUE_TERMINATING_ELEMENT -> SuspensionAction.PROCESS;
      default -> SuspensionAware.processInternalOnly(record);
    };
  }

  private void processEvent(
      final ProcessInstanceIntent intent,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final ExecutableFlowElement element) {

    switch (intent) {
      case ACTIVATE_ELEMENT:
        // If the element instance already exists when its ACTIVATE_ELEMENT command is processed,
        // the command is being re-processed to resolve an incident. Loop detection is then skipped
        // so the retry can proceed instead of raising the same incident again; the retry cooldown
        // governs re-raising on later (fresh) activations.
        final boolean isIncidentResolution = stateBehavior.getElementInstance(context) != null;
        final var activatingContext = stateTransitionBehavior.transitionToActivating(context);
        stateTransitionBehavior
            .onElementActivating(element, activatingContext, isIncidentResolution)
            .flatMap(ok -> runLoopDetection(element, activatingContext, isIncidentResolution))
            .flatMap(
                ok -> beforeActivating(element, processor, activatingContext, isIncidentResolution))
            .ifLeft(failure -> incidentBehavior.createIncident(failure, activatingContext));
        break;
      case COMPLETE_ELEMENT:
        final var completingContext = stateTransitionBehavior.transitionToCompleting(context);
        processor
            .onComplete(element, completingContext)
            .flatMap(ok -> afterCompleting(element, processor, completingContext))
            .ifLeft(failure -> incidentBehavior.createIncident(failure, completingContext));
        break;
      case TERMINATE_ELEMENT:
        final var terminatingContext = stateTransitionBehavior.transitionToTerminating(context);
        final var transitionOutcome = processor.onTerminate(element, terminatingContext);
        if (transitionOutcome == TransitionOutcome.CONTINUE) {
          afterTerminating(element, processor, terminatingContext)
              .ifLeft(failure -> incidentBehavior.createIncident(failure, terminatingContext));
        }
        break;
      case COMPLETE_EXECUTION_LISTENER:
        final ProcessInstanceIntent elementState =
            stateBehavior.getElementInstance(context).getState();
        final var node = (ExecutableFlowNode) element;
        switch (elementState) {
          case ELEMENT_ACTIVATING ->
              (node instanceof ExecutableMultiInstanceBody
                      ? onBeforeAllExecutionListenerComplete(node, processor, context)
                      : onStartExecutionListenerComplete(node, processor, context))
                  .ifLeft(failure -> incidentBehavior.createIncident(failure, context));
          case ELEMENT_COMPLETING ->
              onEndExecutionListenerComplete((ExecutableFlowNode) element, processor, context)
                  .ifLeft(failure -> incidentBehavior.createIncident(failure, context));
          case ELEMENT_TERMINATING ->
              onCancelExecutionListenerComplete((ExecutableFlowNode) element, processor, context)
                  .ifLeft(failure -> incidentBehavior.createIncident(failure, context));
          default ->
              throw new BpmnProcessingException(
                  context, String.format("Unexpected element state: '%s'", elementState));
        }
        break;
      case CONTINUE_TERMINATING_ELEMENT:
        afterTerminating(element, processor, context)
            .ifLeft(failure -> incidentBehavior.createIncident(failure, context));
        break;
      default:
        throw new BpmnProcessingException(
            context,
            String.format(
                "Expected the processor '%s' to handle the event but the intent '%s' is not supported",
                processor.getClass(), intent));
    }
  }

  private Either<Failure, ?> afterActivating(
      final ExecutableFlowElement element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    return processElementWithListeners(
        element,
        context,
        ExecutableFlowNode::getStartExecutionListeners,
        processor::finalizeActivation);
  }

  /**
   * In {@code MultiInstanceActivityTransformer#moveBeforeAllExecutionListenersToMultiInstanceBody}
   * we move {@code beforeAll} execution listeners to multi instance body. That means we shouldn't
   * have a flow node with both {@code beforeAll} and {@code start} event types.
   */
  private Either<Failure, ?> beforeActivating(
      final ExecutableFlowElement element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context,
      final boolean isIncidentResolution) {

    if (element instanceof final ExecutableMultiInstanceBody multiInstanceBody) {
      final var listenerIndex =
          isIncidentResolution
              ? stateBehavior.getElementInstance(context).getExecutionListenerIndex()
              : 0;
      final var nextListener =
          findNextExecutionListener(
              multiInstanceBody.getBeforeAllExecutionListeners(), listenerIndex);
      if (nextListener.isPresent()) {
        return createExecutionListenerJob(context, element, nextListener.get());
      }
    }

    return runActivationChain(element, processor, context, isIncidentResolution);
  }

  private Either<Failure, ?> runActivationChain(
      final ExecutableFlowElement element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context,
      final boolean isIncidentResolution) {
    if (!isIncidentResolution
        && element instanceof final ExecutableExclusiveGateway gateway
        && loopDetectionBehavior.canDeferExclusiveGatewayBreach(gateway)) {
      return processors.getExclusiveGatewayProcessor().finalizeActivation(gateway, context, true);
    }
    if (!isIncidentResolution
        && element instanceof final ExecutableMultiInstanceBody multiInstanceBody) {
      final var emptyCollectionCheck =
          loopDetectionBehavior.checkEmptyMultiInstanceBodyActivationThreshold(
              context,
              multiInstanceBody.getInnerActivity().getElementType(),
              () -> isInputCollectionEmpty(multiInstanceBody, context));
      if (emptyCollectionCheck.isLeft()) {
        return emptyCollectionCheck;
      }
    }
    return processor
        .onActivate(element, context)
        .flatMap(ok -> afterActivating(element, processor, context));
  }

  private Either<Failure, ?> afterCompleting(
      final ExecutableFlowElement element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    return processElementWithListeners(
        element,
        context,
        ExecutableFlowNode::getEndExecutionListeners,
        processor::finalizeCompletion);
  }

  private Either<Failure, ?> afterTerminating(
      final ExecutableFlowElement element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    return processElementWithListeners(
        element,
        context,
        ExecutableFlowNode::getCancelExecutionListeners,
        (e, c) -> doFinalizeTermination(processor, e, c));
  }

  private Either<Failure, ?> processElementWithListeners(
      final ExecutableFlowElement element,
      final BpmnElementContext context,
      final Function<ExecutableFlowNode, List<ExecutionListener>> listenersGetter,
      final BiFunction<ExecutableFlowElement, BpmnElementContext, Either<Failure, ?>> finalizer) {

    if (!(element instanceof final ExecutableFlowNode node)) {
      // other elements, like sequence flows, do not have execution listeners
      // assume that the element is processed already
      return BpmnElementProcessor.SUCCESS;
    }

    final List<ExecutionListener> listeners = listenersGetter.apply(node);
    if (listeners.isEmpty()) {
      return finalizer.apply(element, context);
    }

    return createExecutionListenerJob(context, element, listeners.getFirst());
  }

  private Either<Failure, ?> createExecutionListenerJob(
      final BpmnElementContext context,
      final ExecutableFlowElement element,
      final ExecutionListener listener) {
    return jobBehavior
        .evaluateJobExpressions(listener.getJobWorkerProperties(), context)
        .thenDo(
            elJobProperties ->
                jobBehavior.createNewExecutionListenerJob(
                    context, elJobProperties, listener, element));
  }

  /**
   * Continues the {@code beforeAll} listener chain after one job completes. Variables produced by
   * the listener are merged into the multi-instance body's local scope so the {@code
   * inputCollection} expression can read them. When all {@code beforeAll} listeners have completed,
   * the activation chain runs (see {@link #runActivationChain}), which evaluates the input
   * collection and activates the inner instances.
   */
  public Either<Failure, ?> onBeforeAllExecutionListenerComplete(
      final ExecutableFlowNode element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    mergeVariablesOfExecutionListener(context, true);
    return onExecutionListenerComplete(
        element,
        context,
        ExecutableFlowNode::getBeforeAllExecutionListeners,
        (el, ctx) -> runActivationChain(el, processor, ctx, false));
  }

  public Either<Failure, ?> onStartExecutionListenerComplete(
      final ExecutableFlowNode element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    mergeVariablesOfExecutionListener(context, true);
    return onExecutionListenerComplete(
        element,
        context,
        ExecutableFlowNode::getStartExecutionListeners,
        processor::finalizeActivation);
  }

  public Either<Failure, ?> onEndExecutionListenerComplete(
      final ExecutableFlowNode element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    mergeVariablesOfExecutionListener(context, false);
    return onExecutionListenerComplete(
        element,
        context,
        ExecutableFlowNode::getEndExecutionListeners,
        processor::finalizeCompletion);
  }

  public Either<Failure, ?> onCancelExecutionListenerComplete(
      final ExecutableFlowNode element,
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final BpmnElementContext context) {
    mergeVariablesOfExecutionListener(context, false);
    return onExecutionListenerComplete(
        element,
        context,
        ExecutableFlowNode::getCancelExecutionListeners,
        (e, c) -> doFinalizeTermination(processor, e, c));
  }

  private Either<Failure, ?> onExecutionListenerComplete(
      final ExecutableFlowNode element,
      final BpmnElementContext context,
      final Function<ExecutableFlowNode, List<ExecutionListener>> listenersGetter,
      final BiFunction<ExecutableFlowElement, BpmnElementContext, Either<Failure, ?>> finalizer) {

    final List<ExecutionListener> listeners = listenersGetter.apply(element);
    final int currentListenerIndex =
        stateBehavior.getElementInstance(context).getExecutionListenerIndex();
    final Optional<ExecutionListener> nextListener =
        findNextExecutionListener(listeners, currentListenerIndex);
    return nextListener.isPresent()
        ? createExecutionListenerJob(context, element, nextListener.get())
        : finalizer.apply(element, context);
  }

  private Optional<ExecutionListener> findNextExecutionListener(
      final List<ExecutionListener> listeners, final int nextListenerIndex) {
    return listeners.stream().skip(nextListenerIndex).findFirst();
  }

  private void mergeVariablesOfExecutionListener(
      final BpmnElementContext context, final boolean local) {
    Optional.ofNullable(eventScopeInstanceState.peekEventTrigger(context.getElementInstanceKey()))
        .ifPresent(
            eventTrigger -> {
              if (eventTrigger.getVariables().capacity() > 0) {
                final long scopeKey =
                    local || context.getFlowScopeKey() <= 0
                        ? context.getElementInstanceKey()
                        : context.getFlowScopeKey();

                try {
                  variableBehavior.mergeLocalDocument(
                      scopeKey,
                      context.getProcessDefinitionKey(),
                      context.getProcessInstanceKey(),
                      context.getRootProcessInstanceKey(),
                      context.getStorageOrdinal(),
                      context.getBpmnProcessId(),
                      context.getTenantId(),
                      eventTrigger.getVariables(),
                      listenerCompletionSource
                          .setElementInstanceKey(context.getElementInstanceKey())
                          .setElementId(context.getElementId()));
                } catch (final ValidationException e) {
                  throw new IllegalArgumentException(
                      "Failed to merge variables produced by execution listener into scope "
                          + scopeKey,
                      e);
                }
              }

              eventTriggerBehavior.processEventTriggered(
                  eventTrigger.getEventKey(),
                  context.getProcessDefinitionKey(),
                  eventTrigger.getProcessInstanceKey(),
                  context.getStorageOrdinal(),
                  context.getTenantId(),
                  context.getElementInstanceKey(),
                  eventTrigger.getElementId());
            });
  }

  /**
   * Runs the loop-detection activation-threshold check when it applies to this element activation,
   * otherwise short-circuits to success.
   */
  private Either<Failure, ?> runLoopDetection(
      final ExecutableFlowElement element,
      final BpmnElementContext context,
      final boolean isIncidentResolution) {
    if (isIncidentResolution) {
      // Resolving a loop-detection incident lets the activation proceed instead of raising the same
      // incident again; the retry cooldown governs re-raising on later fresh activations.
      return BpmnElementProcessor.SUCCESS;
    }
    if (!LoopDetectionFilter.shouldCount(context.getRecordValue())) {
      return BpmnElementProcessor.SUCCESS;
    }
    // Multi-instance children are gated on the body type being enabled and are checked against
    // their own (inner) element type; all other elements use the plain activation-threshold check.
    final var flowScopeInstance = stateBehavior.getFlowScopeInstance(context);
    if (LoopDetectionFilter.isMultiInstanceChild(flowScopeInstance)) {
      return loopDetectionBehavior.checkMultiInstanceChildActivationThreshold(context);
    }
    if (element instanceof final ExecutableExclusiveGateway gateway
        && loopDetectionBehavior.canDeferExclusiveGatewayBreach(gateway)) {
      return BpmnElementProcessor.SUCCESS;
    }
    return loopDetectionBehavior.checkActivationThreshold(context);
  }

  private boolean isInputCollectionEmpty(
      final ExecutableMultiInstanceBody element, final BpmnElementContext context) {
    // An invalid collection is not treated as empty: the body raises its own incident on
    // activation.
    final var inputCollection = inputCollectionBehavior.getInputCollection(element, context);
    return inputCollection.isRight() && inputCollection.get().isEmpty();
  }

  private ExecutableFlowElement getElement(
      final ProcessInstanceRecord recordValue,
      final BpmnElementProcessor<ExecutableFlowElement> processor) {

    return processState.getFlowElement(
        recordValue.getProcessDefinitionKey(),
        recordValue.getTenantId(),
        recordValue.getElementIdBuffer(),
        processor.getType());
  }

  private Either<Failure, ?> doFinalizeTermination(
      final BpmnElementProcessor<ExecutableFlowElement> processor,
      final ExecutableFlowElement element,
      final BpmnElementContext context) {
    processor.finalizeTermination(element, context);
    return BpmnElementProcessor.SUCCESS;
  }
}
