/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.container;

import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_ACTIVATED;
import static io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent.ELEMENT_TERMINATED;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.engine.processing.bpmn.BpmnElementContextImpl;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnBehaviors;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateBehavior;
import io.camunda.zeebe.engine.processing.bpmn.behavior.BpmnStateTransitionBehavior;
import io.camunda.zeebe.engine.processing.bpmn.multiinstance.MultiInstanceChildActivator;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableMultiInstanceBody;
import io.camunda.zeebe.engine.processing.streamprocessor.writers.StateWriter;
import io.camunda.zeebe.engine.state.appliers.EventAppliers;
import io.camunda.zeebe.engine.state.instance.ElementInstance;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.protocol.impl.record.value.multiinstance.MultiInstanceRecord;
import io.camunda.zeebe.protocol.impl.record.value.processinstance.ProcessInstanceRecord;
import io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.test.util.MsgPackUtil;
import java.util.List;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

@ExtendWith(ProcessingStateExtension.class)
class MultiInstanceBodyProcessorTest {

  private MutableProcessingState state;

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldFinishAnOlderBodyWithoutResumingActivation(final boolean hasOtherActiveChild) {
    // given: an older body was short-circuited by its completion condition before it spawned
    // all three children, and has no persisted completion flag or collection size.
    final long bodyKey = state.getKeyGenerator().nextKey();
    final var bodyRecord =
        new ProcessInstanceRecord().setBpmnElementType(BpmnElementType.MULTI_INSTANCE_BODY);
    final var body = new ElementInstance(bodyKey, ELEMENT_ACTIVATED, bodyRecord);
    body.setMultiInstanceLoopCounter(2);
    final var remainingChild =
        hasOtherActiveChild
            ? new ElementInstance(
                state.getKeyGenerator().nextKey(),
                body,
                ELEMENT_ACTIVATED,
                new ProcessInstanceRecord().setFlowScopeKey(bodyKey))
            : null;
    state.getElementInstanceState().createInstance(body);
    if (remainingChild != null) {
      state.getElementInstanceState().createInstance(remainingChild);
    }
    final var appliers = new EventAppliers();
    appliers.registerEventAppliers(state);
    appliers.applyState(
        bodyKey,
        MultiInstanceIntent.INPUT_COLLECTION_EVALUATED,
        new MultiInstanceRecord()
            .setInputCollection(
                List.of(
                    MsgPackUtil.asMsgPack("1"),
                    MsgPackUtil.asMsgPack("2"),
                    MsgPackUtil.asMsgPack("3"))),
        1);

    final var context = new BpmnElementContextImpl();
    final var bodyContext = context.copy(bodyKey, bodyRecord, ELEMENT_ACTIVATED);
    final var childContext =
        context.copy(
            state.getKeyGenerator().nextKey(),
            new ProcessInstanceRecord().setFlowScopeKey(bodyKey),
            ELEMENT_TERMINATED);
    final var behaviors = mock(BpmnBehaviors.class);
    final var childActivator = mock(MultiInstanceChildActivator.class);
    final var transitions = mock(BpmnStateTransitionBehavior.class);
    when(behaviors.stateBehavior()).thenReturn(new BpmnStateBehavior(state, null));
    when(behaviors.multiInstanceChildActivator()).thenReturn(childActivator);
    final var processor =
        new MultiInstanceBodyProcessor(behaviors, transitions, mock(StateWriter.class));

    // when
    processor.onChildTerminated(mock(ExecutableMultiInstanceBody.class), bodyContext, childContext);

    // then
    verifyNoInteractions(childActivator);
    if (hasOtherActiveChild) {
      verifyNoInteractions(transitions);
    } else {
      verify(transitions).completeElement(bodyContext);
    }
  }
}
