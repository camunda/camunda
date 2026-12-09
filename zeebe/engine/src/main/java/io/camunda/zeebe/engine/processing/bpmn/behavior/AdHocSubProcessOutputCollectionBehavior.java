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
import io.camunda.zeebe.msgpack.spec.MsgPackHelper;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackType;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.jspecify.annotations.NullMarked;

@NullMarked
public class AdHocSubProcessOutputCollectionBehavior {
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
      final BpmnElementContext adHocSubProcessContext, final DirectBuffer variableName) {
    stateBehavior.setLocalVariable(
        adHocSubProcessContext, variableName, BufferUtil.wrapArray(MsgPackHelper.EMPTY_ARRAY));
  }

  /** Propagates the output collection of the ad-hoc sub-process to its flow scope. */
  public void propagateOutputCollection(
      final BpmnElementContext adHocSubProcessContext, final DirectBuffer variableName) {
    stateBehavior.propagateVariable(adHocSubProcessContext, variableName);
  }

  /**
   * Appends the value to the output collection in the scope of the ad-hoc sub-process. Evaluate the
   * value before you call this, because reading the collection reuses a shared buffer.
   */
  public Either<Failure, Void> appendToOutputCollection(
      final BpmnElementContext adHocSubProcessContext,
      final DirectBuffer variableName,
      final DirectBuffer newValue) {
    final var currentCollection =
        stateBehavior.getLocalVariable(adHocSubProcessContext, variableName);

    return append(currentCollection, newValue)
        .flatMap(
            updatedCollection -> {
              stateBehavior.setLocalVariable(
                  adHocSubProcessContext, variableName, updatedCollection);
              return Either.rightVoid();
            });
  }

  private Either<Failure, DirectBuffer> append(
      final DirectBuffer outputCollection, final DirectBuffer newValue) {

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

    return Either.right(updatedOutputCollectionBuffer);
  }
}
