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
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableAdHocSubProcess;
import io.camunda.zeebe.msgpack.spec.MsgPackHelper;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackType;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.protocol.impl.record.value.variable.VariableSourceRecord;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class AdHocSubProcessOutputCollectionBehavior {

  /** The item index of a write that fills no item of the collection. */
  private static final int NO_ITEM_INDEX = -1;

  private final VariableSourceRecord outputCollectionSource =
      new VariableSourceRecord()
          .setType(VariableOperationType.AD_HOC_SUB_PROCESS_OUTPUT_COLLECTION);

  private final MsgPackReader outputCollectionReader = new MsgPackReader();
  private final MsgPackWriter outputCollectionWriter = new MsgPackWriter();
  private final ExpandableArrayBuffer outputCollectionBuffer = new ExpandableArrayBuffer();
  private final DirectBuffer updatedOutputCollectionBuffer = new UnsafeBuffer(0, 0);

  private final BpmnStateBehavior stateBehavior;

  public AdHocSubProcessOutputCollectionBehavior(final BpmnStateBehavior stateBehavior) {
    this.stateBehavior = stateBehavior;
  }

  /** Creates the output collection in the scope of the ad-hoc sub-process, as an empty list. */
  public void initializeOutputCollection(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final DirectBuffer variableName) {
    stateBehavior.setLocalVariable(
        adHocSubProcessContext,
        variableName,
        BufferUtil.wrapArray(MsgPackHelper.EMPTY_ARRAY),
        outputCollectionSource(adHocSubProcess, adHocSubProcessContext, NO_ITEM_INDEX));
  }

  /**
   * Propagates the output collection of the ad-hoc sub-process to the nearest enclosing scope that
   * has it, or else to the process instance.
   */
  public void propagateOutputCollection(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final DirectBuffer variableName) {
    stateBehavior.propagateVariable(
        adHocSubProcessContext,
        variableName,
        outputCollectionSource(adHocSubProcess, adHocSubProcessContext, NO_ITEM_INDEX));
  }

  /**
   * Appends the value to the output collection in the scope of the ad-hoc sub-process. The item
   * index of the write is the size of the collection before the append. Evaluate the value before
   * you call this, because reading the collection reuses a shared buffer.
   */
  public Either<Failure, Void> appendToOutputCollection(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final DirectBuffer variableName,
      final DirectBuffer newValue) {
    final var outputCollection =
        stateBehavior.getLocalVariable(adHocSubProcessContext, variableName);

    // read output collection
    outputCollectionReader.wrap(outputCollection, 0, outputCollection.capacity());
    final var token = outputCollectionReader.readToken();
    if (token.getType() != MsgPackType.ARRAY) {
      return Either.left(
          new Failure(
              "The output collection has the wrong type. Expected %s but was %s."
                  .formatted(MsgPackType.ARRAY, token.getType()),
              ErrorType.EXTRACT_VALUE_ERROR));
    }
    final int currentSize = token.getSize();
    final int valuesOffset = outputCollectionReader.getOffset();

    // write updated output collection
    outputCollectionWriter.wrap(outputCollectionBuffer, 0);
    outputCollectionWriter.writeArrayHeader(currentSize + 1);
    // add current values
    outputCollectionWriter.writeRaw(
        outputCollection, valuesOffset, outputCollection.capacity() - valuesOffset);
    // add new value
    outputCollectionWriter.writeRaw(newValue);

    final var length = outputCollectionWriter.getOffset();
    updatedOutputCollectionBuffer.wrap(outputCollectionBuffer, 0, length);

    stateBehavior.setLocalVariable(
        adHocSubProcessContext,
        variableName,
        updatedOutputCollectionBuffer,
        outputCollectionSource(adHocSubProcess, adHocSubProcessContext, currentSize));

    return Either.rightVoid();
  }

  /**
   * The causing element of an output collection write is the ad-hoc sub-process instance. The
   * returned record is reused by the next call, so write the variable before you call again.
   */
  private VariableSourceRecord outputCollectionSource(
      final ExecutableAdHocSubProcess adHocSubProcess,
      final BpmnElementContext adHocSubProcessContext,
      final int itemIndex) {
    return outputCollectionSource
        .setElementInstanceKey(adHocSubProcessContext.getElementInstanceKey())
        .setElementId(adHocSubProcess.getId())
        .setItemIndex(itemIndex);
  }
}
