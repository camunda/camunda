/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.behavior;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContext;
import io.camunda.zeebe.engine.processing.common.ExpressionLabel;
import io.camunda.zeebe.engine.processing.common.ExpressionProcessor;
import io.camunda.zeebe.engine.processing.common.Failure;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackToken;
import io.camunda.zeebe.msgpack.spec.MsgPackType;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.util.Either;
import java.util.Optional;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public final class MultiInstanceOutputCollectionBehavior {

  /** The item index of a write that fills no item of the collection. */
  private static final int NO_ITEM_INDEX = -1;

  private final VariableSourceRecord outputCollectionSource =
      new VariableSourceRecord().setType(VariableOperationType.MULTI_INSTANCE_OUTPUT_COLLECTION);

  private final MsgPackReader outputCollectionReader = new MsgPackReader();
  private final MsgPackWriter outputCollectionWriter = new MsgPackWriter();
  private final ExpandableArrayBuffer outputCollectionBuffer = new ExpandableArrayBuffer();
  private final DirectBuffer updatedOutputCollectionBuffer = new UnsafeBuffer(0, 0);

  private final BpmnStateBehavior stateBehavior;
  private final ExpressionProcessor expressionProcessor;

  MultiInstanceOutputCollectionBehavior(
      final BpmnStateBehavior stateBehavior, final ExpressionProcessor expressionProcessor) {
    this.stateBehavior = stateBehavior;
    this.expressionProcessor = expressionProcessor;
  }

  public void initializeOutputCollection(
      final BpmnElementContext context, final DirectBuffer variableName, final int size) {

    outputCollectionWriter.wrap(outputCollectionBuffer, 0);

    // initialize the array with nil
    outputCollectionWriter.writeArrayHeader(size);
    for (var i = 0; i < size; i++) {
      outputCollectionWriter.writeNil();
    }

    final var length = outputCollectionWriter.getOffset();

    stateBehavior.setLocalVariable(
        context,
        variableName,
        outputCollectionBuffer,
        0,
        length,
        outputCollectionSource(context, NO_ITEM_INDEX));
  }

  /** Propagates the output collection of the multi-instance body, when the body has one. */
  public void propagateOutputCollection(
      final ExecutableMultiInstanceBody element, final BpmnElementContext context) {
    element
        .getLoopCharacteristics()
        .getOutputCollection()
        .ifPresent(
            variableName ->
                stateBehavior.propagateVariable(
                    context, variableName, outputCollectionSource(context, NO_ITEM_INDEX)));
  }

  public Either<Failure, Void> updateOutputCollection(
      final ExecutableMultiInstanceBody element,
      final BpmnElementContext childContext,
      final BpmnElementContext flowScopeContext) {

    return element
        .getLoopCharacteristics()
        .getOutputCollection()
        .map(
            variableName ->
                updateOutputCollection(element, childContext, flowScopeContext, variableName))
        .orElse(Either.rightVoid());
  }

  private Either<Failure, Void> updateOutputCollection(
      final ExecutableMultiInstanceBody element,
      final BpmnElementContext childContext,
      final BpmnElementContext flowScopeContext,
      final DirectBuffer variableName) {

    final var loopCounter =
        stateBehavior.getElementInstance(childContext).getMultiInstanceLoopCounter();

    return readOutputElementVariable(element, childContext)
        .flatMap(
            elementVariable -> {
              // we need to read the output element variable before the current collection
              // is read, because readOutputElementVariable(Context) uses the same
              // buffer as getVariableLocal this could also be avoided by cloning the current
              // collection, but that is slower.
              final var currentCollection =
                  stateBehavior.getLocalVariable(flowScopeContext, variableName);
              if (currentCollection == null) {
                return Either.left(
                    new Failure(
                        "Expected the output collection variable '%s' to be of type list, but it was NIL"
                            .formatted(bufferAsString(variableName)),
                        ErrorType.EXTRACT_VALUE_ERROR,
                        flowScopeContext.getElementInstanceKey()));
              }
              return replaceAt(
                      currentCollection,
                      loopCounter,
                      elementVariable,
                      flowScopeContext.getElementInstanceKey(),
                      variableName)
                  .flatMap(
                      updatedCollection -> {
                        // the loop counter is 1-based, the item index is 0-based
                        stateBehavior.setLocalVariable(
                            flowScopeContext,
                            variableName,
                            updatedCollection,
                            outputCollectionSource(flowScopeContext, loopCounter - 1));
                        return Either.rightVoid();
                      });
            });
  }

  /**
   * The causing element of an output collection write is the multi-instance body. The returned
   * record is reused by the next call, so write the variable before you call again.
   */
  private VariableSourceRecord outputCollectionSource(
      final BpmnElementContext bodyContext, final int itemIndex) {
    return outputCollectionSource
        .setElementInstanceKey(bodyContext.getElementInstanceKey())
        .setElementId(bodyContext.getElementId())
        .setItemIndex(itemIndex);
  }

  private Either<Failure, DirectBuffer> readOutputElementVariable(
      final ExecutableMultiInstanceBody element, final BpmnElementContext context) {
    final var expression = element.getLoopCharacteristics().getOutputElement().orElseThrow();
    return expressionProcessor.evaluateAnyExpressionToBuffer(
        expression,
        context.getElementInstanceKey(),
        context.getTenantId(),
        ExpressionLabel.multiInstanceOutputElementExpression(context.getElementId()));
  }

  private Either<Failure, DirectBuffer> replaceAt(
      final DirectBuffer array,
      final int index,
      final DirectBuffer element,
      final long variableScopeKey,
      final DirectBuffer variableName) {

    outputCollectionReader.wrap(array, 0, array.capacity());
    final var token = outputCollectionReader.readToken();

    final var optValidationFailure =
        validateIsCollectionAndHasAppropriateSIze(index, variableScopeKey, variableName, token);
    if (optValidationFailure.isPresent()) {
      return Either.left(optValidationFailure.get());
    }

    outputCollectionReader.skipValues((long) index - 1L);

    final var offsetBefore = outputCollectionReader.getOffset();
    outputCollectionReader.skipValue();
    final var offsetAfter = outputCollectionReader.getOffset();

    outputCollectionWriter.wrap(outputCollectionBuffer, 0);
    outputCollectionWriter.writeRaw(array, 0, offsetBefore);
    outputCollectionWriter.writeRaw(element);
    outputCollectionWriter.writeRaw(array, offsetAfter, array.capacity() - offsetAfter);

    final var length = outputCollectionWriter.getOffset();

    updatedOutputCollectionBuffer.wrap(outputCollectionBuffer, 0, length);
    return Either.right(updatedOutputCollectionBuffer);
  }

  private Optional<Failure> validateIsCollectionAndHasAppropriateSIze(
      final int index,
      final long variableScopeKey,
      final DirectBuffer variableName,
      final MsgPackToken token) {
    if (token.getType() != MsgPackType.ARRAY) {
      return Optional.of(
          new Failure(
              "Unable to update an item in output collection '%s' because the type of the output collection is: %s. This may happen when multiple BPMN elements write to the same variable."
                  .formatted(bufferAsString(variableName), token.getType()),
              ErrorType.EXTRACT_VALUE_ERROR,
              variableScopeKey));
    }

    final int size = token.getSize();
    if (index > size) {
      return Optional.of(
          new Failure(
              "Unable to update an item in output collection '%s' at position %d because the size of the collection is: %d. This may happen when multiple BPMN elements write to the same variable."
                  .formatted(bufferAsString(variableName), index, size),
              ErrorType.EXTRACT_VALUE_ERROR,
              variableScopeKey));
    }
    return Optional.empty();
  }
}
