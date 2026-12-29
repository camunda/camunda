/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.appliers;

import static io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent.INPUT_COLLECTION_EVALUATED;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Collections;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(ProcessingStateExtension.class)
class MultiInstanceInputCollectionEvaluatedApplierTest {

  private final EventAppliers appliers = new EventAppliers();
  private MutableProcessingState state;
  private long bodyKey;

  @BeforeEach
  void createBody() {
    appliers.registerEventAppliers(state);
    bodyKey = state.getKeyGenerator().nextKey();
    state
        .getElementInstanceState()
        .newInstance(
            bodyKey,
            new ProcessInstanceRecord()
                .setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY)
                .setElementId(Strings.newRandomValidBpmnId())
                .setProcessInstanceKey(bodyKey),
            ProcessInstanceIntent.ELEMENT_ACTIVATING);
  }

  @ParameterizedTest
  @ValueSource(ints = {0, 2})
  void shouldStoreEvaluatedSizeOnTheBody(final int size) {
    // given
    final var collection = Collections.nCopies(size, BufferUtil.wrapString("item"));

    // when
    appliers.applyState(
        bodyKey,
        INPUT_COLLECTION_EVALUATED,
        new MultiInstanceRecord().setInputCollection(collection),
        appliers.getLatestVersion(INPUT_COLLECTION_EVALUATED));

    // then
    assertThat(state.getElementInstanceState().getInstance(bodyKey).getMultiInstanceInputSize())
        .isEqualTo(size);
    assertThat(state.getMultiInstanceState().getInputCollection(bodyKey)).contains(collection);
  }

  @Test
  void shouldLeaveSizeUnknownWhenReplayingAVersionOneRecord() {
    // given
    final var collection = Collections.singletonList(BufferUtil.wrapString("item"));

    // when
    appliers.applyState(
        bodyKey,
        INPUT_COLLECTION_EVALUATED,
        new MultiInstanceRecord().setInputCollection(collection),
        1);

    // then
    assertThat(state.getElementInstanceState().getInstance(bodyKey).getMultiInstanceInputSize())
        .isEqualTo(-1);
    assertThat(state.getMultiInstanceState().getInputCollection(bodyKey)).contains(collection);
  }
}
