/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.variable;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.ServiceTaskBuilder;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.VariableOperationType;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import org.assertj.core.groups.Tuple;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;

/**
 * Checks the source of the variables that a multi-instance body writes, on each inner instance and
 * for its output collection. The causing element is the multi-instance body. It has the same
 * element id as the activity, so only its element instance key tells it apart.
 */
public final class MultiInstanceVariableSourceTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final Set<String> LOOP_VARIABLES = Set.of("item", "result", "loopCounter");

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  private final String processId = Strings.newRandomValidBpmnId();
  private final String jobType = Strings.newRandomValidBpmnId();

  @Test
  public void shouldSourceInnerVariablesOfParallelMultiInstanceFromBody() {
    // given
    final long processInstanceKey = createInstance(process(false));

    // when
    completeJobs(processInstanceKey, false);

    // then
    final long bodyKey = bodyKey(processInstanceKey);
    final var innerKeys = innerInstanceKeys(processInstanceKey);
    assertThat(loopVariableRecords(processInstanceKey))
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            MultiInstanceVariableSourceTest::sourceOf)
        .containsExactlyInAnyOrder(loopVariables(bodyKey, innerKeys));
  }

  @Test
  public void shouldSourceInnerVariablesOfSequentialMultiInstanceFromBody() {
    // given
    final long processInstanceKey = createInstance(process(true));

    // when
    // the first job result is written with the job completion source right before the second
    // inner instance writes its loop variables, which must not inherit it
    completeJobs(processInstanceKey, true);

    // then
    final long bodyKey = bodyKey(processInstanceKey);
    final var innerKeys = innerInstanceKeys(processInstanceKey);
    assertThat(loopVariableRecords(processInstanceKey))
        .extracting(
            record -> record.getValue().getName(),
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            MultiInstanceVariableSourceTest::sourceOf)
        .containsExactly(loopVariables(bodyKey, innerKeys));
  }

  @Test
  public void shouldSourceOutputCollectionOfParallelMultiInstanceFromBody() {
    // given
    final long processInstanceKey = createInstance(process(false));

    // when
    // the second item is completed first, so the item index must come from the inner instance and
    // not from the order of completion
    final var innerKeys = innerInstanceKeys(processInstanceKey);
    completeJob(processInstanceKey, innerKeys.get(1), 20);
    completeJob(processInstanceKey, innerKeys.get(0), 10);

    // then
    final long bodyKey = bodyKey(processInstanceKey);
    assertThat(outputCollectionRecords(processInstanceKey))
        .extracting(
            record -> record.getIntent(),
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            MultiInstanceVariableSourceTest::outputCollectionSourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED,
                bodyKey,
                "[null,null]",
                outputCollectionSource(bodyKey, -1)),
            tuple(VariableIntent.UPDATED, bodyKey, "[null,20]", outputCollectionSource(bodyKey, 1)),
            tuple(VariableIntent.UPDATED, bodyKey, "[10,20]", outputCollectionSource(bodyKey, 0)),
            tuple(
                VariableIntent.CREATED,
                processInstanceKey,
                "[10,20]",
                outputCollectionSource(bodyKey, -1)));
  }

  @Test
  public void shouldSourceOutputCollectionOfSequentialMultiInstanceFromBody() {
    // given
    final long processInstanceKey = createInstance(process(true));

    // when
    // the next inner instance writes its loop variables right after an update of the collection,
    // which must not inherit its item index
    completeJobs(processInstanceKey, true);

    // then
    final long bodyKey = bodyKey(processInstanceKey);
    assertThat(outputCollectionRecords(processInstanceKey))
        .extracting(
            record -> record.getIntent(),
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            MultiInstanceVariableSourceTest::outputCollectionSourceOf)
        .containsExactly(
            tuple(
                VariableIntent.CREATED,
                bodyKey,
                "[null,null]",
                outputCollectionSource(bodyKey, -1)),
            tuple(VariableIntent.UPDATED, bodyKey, "[10,null]", outputCollectionSource(bodyKey, 0)),
            tuple(VariableIntent.UPDATED, bodyKey, "[10,20]", outputCollectionSource(bodyKey, 1)),
            tuple(
                VariableIntent.CREATED,
                processInstanceKey,
                "[10,20]",
                outputCollectionSource(bodyKey, -1)));
    assertThat(variableRecords(processInstanceKey))
        .filteredOn(record -> !record.getValue().getName().equals("results"))
        .extracting(record -> record.getValue().getSource().getItemIndex())
        .containsOnly(-1);
  }

  @Test
  public void shouldSourceOutputCollectionPropagatedOutOfSubProcessFromBody() {
    // given
    final long processInstanceKey = createInstance(processWithSubProcess());

    // when
    completeJobs(processInstanceKey, true);

    // then
    // no scope above the sub-process has the collection, so it is created in the process instance
    final long bodyKey = bodyKey(processInstanceKey);
    assertThat(outputCollectionRecords(processInstanceKey))
        .extracting(
            record -> record.getIntent(),
            record -> record.getValue().getScopeKey(),
            record -> record.getValue().getValue(),
            MultiInstanceVariableSourceTest::outputCollectionSourceOf)
        .last()
        .isEqualTo(
            tuple(
                VariableIntent.CREATED,
                processInstanceKey,
                "[10,20]",
                outputCollectionSource(bodyKey, -1)));
  }

  /** The three variables of each inner instance, in the order the body writes them. */
  private static Tuple[] loopVariables(final long bodyKey, final List<Long> innerKeys) {
    return new Tuple[] {
      tuple(
          "item",
          innerKeys.get(0),
          "1",
          tuple(VariableOperationType.MULTI_INSTANCE_INPUT_ELEMENT, bodyKey, "task")),
      tuple(
          "result",
          innerKeys.get(0),
          "null",
          tuple(VariableOperationType.MULTI_INSTANCE_OUTPUT_ELEMENT, bodyKey, "task")),
      tuple(
          "loopCounter",
          innerKeys.get(0),
          "1",
          tuple(VariableOperationType.MULTI_INSTANCE_LOOP_COUNTER, bodyKey, "task")),
      tuple(
          "item",
          innerKeys.get(1),
          "2",
          tuple(VariableOperationType.MULTI_INSTANCE_INPUT_ELEMENT, bodyKey, "task")),
      tuple(
          "result",
          innerKeys.get(1),
          "null",
          tuple(VariableOperationType.MULTI_INSTANCE_OUTPUT_ELEMENT, bodyKey, "task")),
      tuple(
          "loopCounter",
          innerKeys.get(1),
          "2",
          tuple(VariableOperationType.MULTI_INSTANCE_LOOP_COUNTER, bodyKey, "task"))
    };
  }

  private BpmnModelInstance process(final boolean sequential) {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .serviceTask("task", multiInstanceTask(sequential))
        .endEvent()
        .done();
  }

  private BpmnModelInstance processWithSubProcess() {
    return Bpmn.createExecutableProcess(processId)
        .startEvent()
        .subProcess("subProcess")
        .embeddedSubProcess()
        .startEvent()
        .serviceTask("task", multiInstanceTask(true))
        .endEvent()
        .subProcessDone()
        .endEvent()
        .done();
  }

  private Consumer<ServiceTaskBuilder> multiInstanceTask(final boolean sequential) {
    return t ->
        t.zeebeJobType(jobType)
            .multiInstance(
                m -> {
                  if (sequential) {
                    m.sequential();
                  } else {
                    m.parallel();
                  }
                  m.zeebeInputCollectionExpression("[1,2]")
                      .zeebeInputElement("item")
                      .zeebeOutputElementExpression("result")
                      .zeebeOutputCollection("results");
                });
  }

  private long createInstance(final BpmnModelInstance process) {
    ENGINE.deployment().withXmlResource(process).deploy();
    return ENGINE.processInstance().ofBpmnProcessId(processId).create();
  }

  /** Completes both jobs, in the order they were created, optionally with a result variable. */
  private void completeJobs(final long processInstanceKey, final boolean withResult) {
    for (int position = 0; position < 2; position++) {
      final var job =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(jobType)
              .skip(position)
              .getFirst();
      final var completion = ENGINE.job().withKey(job.getKey());
      if (withResult) {
        completion.withVariable("result", 10 * (position + 1));
      }
      completion.complete();
    }
  }

  /** Completes the job of the given inner instance with a result variable. */
  private void completeJob(
      final long processInstanceKey, final long innerInstanceKey, final int result) {
    final var job =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(jobType)
            .filter(record -> record.getValue().getElementInstanceKey() == innerInstanceKey)
            .getFirst();
    ENGINE.job().withKey(job.getKey()).withVariable("result", result).complete();
  }

  private static long bodyKey(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
        .getFirst()
        .getKey();
  }

  private static List<Long> innerInstanceKeys(final long processInstanceKey) {
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.SERVICE_TASK)
        .limit(2)
        .map(Record::getKey)
        .toList();
  }

  /** The created variables of the multi-instance body, until the process instance is completed. */
  private static List<Record<VariableRecordValue>> loopVariableRecords(
      final long processInstanceKey) {
    return variableRecords(processInstanceKey).stream()
        .filter(record -> record.getIntent() == VariableIntent.CREATED)
        .filter(record -> LOOP_VARIABLES.contains(record.getValue().getName()))
        .toList();
  }

  /** The records of the output collection, until the process instance is completed. */
  private static List<Record<VariableRecordValue>> outputCollectionRecords(
      final long processInstanceKey) {
    return variableRecords(processInstanceKey).stream()
        .filter(record -> record.getValue().getName().equals("results"))
        .toList();
  }

  /** Returns the variable records until the process instance is completed. */
  private static List<Record<VariableRecordValue>> variableRecords(final long processInstanceKey) {
    return RecordingExporter.records()
        .betweenProcessInstance(processInstanceKey)
        .variableRecords()
        .toList();
  }

  private static Tuple outputCollectionSource(final long bodyKey, final int itemIndex) {
    return tuple(
        VariableOperationType.MULTI_INSTANCE_OUTPUT_COLLECTION, bodyKey, "task", itemIndex);
  }

  private static Tuple outputCollectionSourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(
        source.getType(),
        source.getElementInstanceKey(),
        source.getElementId(),
        source.getItemIndex());
  }

  private static Tuple sourceOf(final Record<VariableRecordValue> record) {
    final var source = record.getValue().getSource();
    return tuple(source.getType(), source.getElementInstanceKey(), source.getElementId());
  }
}
