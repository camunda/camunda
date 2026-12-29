/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.bpmn.multiinstance;

import static io.camunda.zeebe.protocol.record.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;
import static org.junit.Assume.assumeTrue;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.model.bpmn.builder.MultiInstanceLoopCharacteristicsBuilder;
import io.camunda.zeebe.model.bpmn.builder.zeebe.MessageBuilder;
import io.camunda.zeebe.model.bpmn.instance.ServiceTask;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.JobBatchIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.VariableIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.VariableRecordValue;
import io.camunda.zeebe.test.util.BrokerClassRuleHelper;
import io.camunda.zeebe.test.util.JsonUtil;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.collection.Maps;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.assertj.core.groups.Tuple;
import org.junit.Before;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.Parameterized;

@RunWith(Parameterized.class)
public final class MultiInstanceActivityTest {

  @ClassRule public static final EngineRule ENGINE = EngineRule.singlePartition();

  private static final String PROCESS_ID = "process";
  private static final String ELEMENT_ID = "task";

  private static final String INPUT_COLLECTION_EXPRESSION = "items";
  private static final String INPUT_ELEMENT_VARIABLE = "item";
  private static final List<Integer> INPUT_COLLECTION = List.of(10, 20, 30);
  private static final String OUTPUT_COLLECTION_VARIABLE = "results";
  private static final String OUTPUT_ELEMENT_EXPRESSION = "result";
  private static final List<Integer> OUTPUT_COLLECTION = List.of(11, 22, 33);
  private static final String COMPLETION_CONDITION_EXPRESSION = "=x";

  private static final String MESSAGE_CORRELATION_KEY_VARIABLE = "correlationKey";
  private static final String MESSAGE_CORRELATION_KEY = "key-123";
  private static final String MESSAGE_NAME = "message";

  private static final Consumer<MultiInstanceLoopCharacteristicsBuilder> INPUT_VARIABLE_BUILDER =
      multiInstance(
          m ->
              m.zeebeInputCollectionExpression(INPUT_COLLECTION_EXPRESSION)
                  .zeebeInputElement(INPUT_ELEMENT_VARIABLE)
                  .zeebeOutputElementExpression(OUTPUT_ELEMENT_EXPRESSION)
                  .zeebeOutputCollection(OUTPUT_COLLECTION_VARIABLE));

  private static final Consumer<MessageBuilder> MESSAGE_BUILDER =
      m -> m.name(MESSAGE_NAME).zeebeCorrelationKeyExpression(MESSAGE_CORRELATION_KEY_VARIABLE);

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule public final BrokerClassRuleHelper helper = new BrokerClassRuleHelper();

  @Parameterized.Parameter(0)
  public String loopCharacteristics;

  @Parameterized.Parameter(1)
  public Consumer<MultiInstanceLoopCharacteristicsBuilder> miBuilder;

  @Parameterized.Parameter(2)
  public List<Tuple> expectedLifecycle;

  private String jobType;

  private BpmnModelInstance process(
      final Consumer<MultiInstanceLoopCharacteristicsBuilder> builder) {
    return Bpmn.createExecutableProcess(PROCESS_ID)
        .startEvent()
        .serviceTask(
            ELEMENT_ID,
            t -> t.zeebeJobType(jobType).multiInstance(INPUT_VARIABLE_BUILDER.andThen(builder)))
        .endEvent()
        .done();
  }

  @Parameterized.Parameters(name = "{0} multi-instance")
  public static Object[][] parameters() {
    return new Object[][] {
      {"parallel", multiInstance(m -> m.parallel()), parallelLifecycle()},
      {"sequential", multiInstance(m -> m.sequential()), sequentialLifecycle()},
    };
  }

  @Before
  public void init() {
    jobType = helper.getJobType();
  }

  private static Consumer<MultiInstanceLoopCharacteristicsBuilder> multiInstance(
      final Consumer<MultiInstanceLoopCharacteristicsBuilder> builder) {
    return builder;
  }

  private static List<Tuple> parallelLifecycle() {
    return Arrays.asList(
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  private static List<Tuple> sequentialLifecycle() {
    return Arrays.asList(
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETING),
        tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test
  public void shouldActivateActivitiesWithLoopCharacteristics() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(expectedLifecycle);
  }

  @Test
  public void shouldActivateActivitiesForEachElement() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_ACTIVATED));
  }

  @Test
  public void shouldCreateOneJobForEachElement() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.jobRecords(JobIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .limit(INPUT_COLLECTION.size()))
        .hasSize(INPUT_COLLECTION.size())
        .extracting(Record::getValue)
        .extracting(JobRecordValue::getElementId)
        .containsOnly(ELEMENT_ID);
  }

  @Test
  public void shouldCompleteBodyWhenAllJobsAreCompleted() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test
  public void shouldCompleteBodyWhenCompleteConditionEvaluateTrue() {
    // given
    final var variables = Map.of(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION, "x", true);
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(COMPLETION_CONDITION_EXPRESSION))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withVariables(variables).create();

    final int completedJobs = 1;
    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    if ("parallel".equals(loopCharacteristics)) {
      // after 1 has completed, the others must be terminated
      final var expectedNumberOfTerminatedServiceTasks = INPUT_COLLECTION.size() - completedJobs;
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("all non-completed service tasks have terminated")
          .isEqualTo(expectedNumberOfTerminatedServiceTasks);
    } else {
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("only 1 out of 3 sequential service tasks has activated")
          .isEqualTo(1);
    }
  }

  @Test
  public void shouldCompleteBodyWhenLastInstanceCompleteConditionEvaluateTrue() {
    // given
    final var variables = Map.of(INPUT_COLLECTION_EXPRESSION, List.of(10, 20), "x", false);
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(COMPLETION_CONDITION_EXPRESSION))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withVariables(variables).create();

    final int completedJobs = 1;
    completeJobs(processInstanceKey, completedJobs);

    // update the variable `x`
    ENGINE.variables().ofScope(processInstanceKey).withDocument(Maps.of(entry("x", true))).update();

    // and complete the last instance
    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test
  public void shouldCompleteBodyWhenCompleteConditionAccessInputDataItemEvaluateTrue() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(process(miBuilder.andThen(m -> m.completionCondition("= item = 20"))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    final int completedJobs = 2;
    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    if ("parallel".equals(loopCharacteristics)) {
      // after 2 has completed, the others must be terminated
      final var expectedNumberOfTerminatedServiceTasks = INPUT_COLLECTION.size() - completedJobs;
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("all non-completed service tasks have terminated")
          .isEqualTo(expectedNumberOfTerminatedServiceTasks);
    } else {
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("only 2 out of 3 sequential service tasks has activated")
          .isEqualTo(2);
    }
  }

  @Test
  public void shouldCompleteBodyWhenCompleteConditionEvaluateFalse() {
    // given
    final var variables = Map.of(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION, "x", false);
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(COMPLETION_CONDITION_EXPRESSION))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withVariables(variables).create();

    final int completedJobs = 3;
    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test
  public void shouldGoThroughMultiInstanceActivity() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted())
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.START_EVENT, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SEQUENCE_FLOW, ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SEQUENCE_FLOW, ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN),
            tuple(BpmnElementType.END_EVENT, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.PROCESS, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test
  public void shouldSetInputElementVariable() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.jobBatchRecords(JobBatchIntent.ACTIVATED).withType(jobType).limit(3))
        .flatExtracting(r -> r.getValue().getJobs())
        .extracting(j -> j.getVariables().get(INPUT_ELEMENT_VARIABLE))
        .containsExactlyElementsOf(INPUT_COLLECTION);

    final List<String> jsonInputCollection =
        INPUT_COLLECTION.stream().map(JsonUtil::toJson).collect(Collectors.toList());

    assertThat(
            RecordingExporter.variableRecords(VariableIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .withName(INPUT_ELEMENT_VARIABLE)
                .limit(3))
        .extracting(r -> r.getValue().getValue())
        .containsExactlyElementsOf(jsonInputCollection);
  }

  @Test
  public void shouldNotPropagateInputElementVariable() {
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withScopeKey(processInstanceKey))
        .extracting(r -> r.getValue().getName())
        .doesNotContain(INPUT_ELEMENT_VARIABLE);
  }

  @Test
  public void shouldCancelJobsOnTermination() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, 1);

    // when
    final Record<JobRecordValue> createdJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst();

    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertThat(
            RecordingExporter.jobRecords(JobIntent.CANCELED)
                .withProcessInstanceKey(processInstanceKey)
                .limit(1))
        .hasSize(1)
        .extracting(Record::getKey)
        .containsExactly(createdJob.getKey());
  }

  @Test
  public void shouldTerminateInstancesOnTerminatingBody() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    final int completedJobs = INPUT_COLLECTION.size() - 1;
    completeJobs(processInstanceKey, completedJobs);

    // when
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementId(ELEMENT_ID)
        .withElementType(BpmnElementType.SERVICE_TASK)
        .skip(completedJobs)
        .exists();

    ENGINE.processInstance().withInstanceKey(processInstanceKey).cancel();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceTerminated()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_TERMINATING),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_TERMINATING),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_TERMINATED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_TERMINATED));
  }

  @Test
  public void shouldSkipIfCollectionIsEmpty() {
    // when
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, Collections.emptyList())
            .create();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withElementId(ELEMENT_ID)
                .limit(6))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsExactly(
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ACTIVATE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_ACTIVATED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    assertThat(
            RecordingExporter.processInstanceRecords()
                .filterRootScope()
                .limitToProcessInstanceCompleted())
        .extracting(Record::getIntent)
        .contains(ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  @Test
  public void shouldIgnoreInputElementVariableIfNotDefined() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m ->
                        m.zeebeInputCollectionExpression(INPUT_COLLECTION_EXPRESSION)
                            .zeebeInputElement(null))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.jobBatchRecords(JobBatchIntent.ACTIVATED)
                .withType(jobType)
                .limit(INPUT_COLLECTION.size()))
        .flatExtracting(r -> r.getValue().getJobs())
        .flatExtracting(j -> j.getVariables().keySet())
        .doesNotContain(INPUT_ELEMENT_VARIABLE);
  }

  @Test
  public void shouldIterateOverNestedInputCollection() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m ->
                        m.zeebeInputCollectionExpression("nested." + INPUT_COLLECTION_EXPRESSION))))
        .deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(
                "nested", Collections.singletonMap(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION))
            .create();

    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .limit(INPUT_COLLECTION.size())
        .exists();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.jobBatchRecords(JobBatchIntent.ACTIVATED)
                .withType(jobType)
                .limit(INPUT_COLLECTION.size()))
        .flatExtracting(r -> r.getValue().getJobs())
        .extracting(j -> j.getVariables().get(INPUT_ELEMENT_VARIABLE))
        .containsExactlyElementsOf(INPUT_COLLECTION);
  }

  @Test
  public void shouldCollectNestedOutputElements() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m -> m.zeebeOutputElementExpression(OUTPUT_ELEMENT_EXPRESSION + ".nested"))))
        .deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // complete jobs
    completeJobs(
        processInstanceKey,
        INPUT_COLLECTION.size(),
        i -> Map.of("nested", OUTPUT_COLLECTION.get(i)));

    // then
    assertThat(
            RecordingExporter.variableRecords(VariableIntent.CREATED)
                .withName(OUTPUT_ELEMENT_EXPRESSION) // without '.nested'
                .withValue("null")
                .limit(INPUT_COLLECTION.size()))
        .hasSize(INPUT_COLLECTION.size());

    assertThat(
            RecordingExporter.variableRecords()
                .withName(OUTPUT_COLLECTION_VARIABLE)
                .withScopeKey(processInstanceKey)
                .getFirst()
                .getValue())
        .hasValue(JsonUtil.toJson(OUTPUT_COLLECTION));
  }

  @Test
  public void shouldCollectOutputElementsFromExpression() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m ->
                        m.zeebeOutputElementExpression(
                            "number(string(loopCounter) + string(loopCounter))"))))
        .deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // complete jobs
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .map(Record::getValue)
                .map(VariableRecordValue::getName))
        .noneMatch("number(string(loopCounter) + string(loopCounter))"::equals);

    assertThat(
            RecordingExporter.variableRecords()
                .withName(OUTPUT_COLLECTION_VARIABLE)
                .withScopeKey(processInstanceKey)
                .getFirst()
                .getValue())
        .hasValue(JsonUtil.toJson(OUTPUT_COLLECTION));
  }

  @Test
  public void shouldSetOutputCollectionVariable() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    final var variableRecord =
        RecordingExporter.variableRecords()
            .withName(OUTPUT_COLLECTION_VARIABLE)
            .withScopeKey(processInstanceKey)
            .getFirst();

    assertThat(variableRecord.getValue()).hasValue(JsonUtil.toJson(OUTPUT_COLLECTION));
  }

  @Test
  public void shouldCollectOutputInVariable() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    final var multiInstanceBody =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .getFirst();

    assertThat(
            RecordingExporter.variableRecords()
                .withName(OUTPUT_COLLECTION_VARIABLE)
                .withScopeKey(multiInstanceBody.getKey())
                .limit(INPUT_COLLECTION.size() + 1))
        .extracting(r -> r.getValue().getValue())
        .contains("[null,null,null]", "[11,null,null]", "[11,22,null]", "[11,22,33]");
  }

  @Test
  public void shouldSetOutputElementVariable() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.variableRecords(VariableIntent.CREATED)
                .withName(OUTPUT_ELEMENT_EXPRESSION)
                .limit(INPUT_COLLECTION.size()))
        .extracting(r -> r.getValue().getValue())
        .containsOnly("null");

    assertThat(
            RecordingExporter.variableRecords(VariableIntent.UPDATED)
                .withName(OUTPUT_ELEMENT_EXPRESSION)
                .limit(INPUT_COLLECTION.size()))
        .extracting(r -> r.getValue().getValue())
        .containsExactlyElementsOf(
            OUTPUT_COLLECTION.stream().map(JsonUtil::toJson).collect(Collectors.toList()));
  }

  @Test
  public void shouldNotInitializeOutputElementVariableIfSameNameAsInputElement() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m ->
                        m.zeebeInputElement(INPUT_ELEMENT_VARIABLE)
                            .zeebeOutputElementExpression(INPUT_ELEMENT_VARIABLE))))
        .deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // note that this completes the jobs with a variable `result`, but these results are not
    // collected  because the output element is set to `item` instead of `result`.
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.variableRecords()
                .limit(
                    v ->
                        v.getIntent() == VariableIntent.UPDATED
                            && v.getValue().getName().equals(OUTPUT_COLLECTION_VARIABLE)
                            && v.getValue().getValue().equals("[10,20,30]")))
        .extracting(Record::getIntent, r -> r.getValue().getName(), r -> r.getValue().getValue())
        .describedAs("The output element variable is not nil initialized")
        // note that output element expression is set to INPUT_ELEMENT_VARIABLE, so we assert that
        // the output element var is not nil initialized by checking the input element var's value
        .doesNotContain(tuple(VariableIntent.CREATED, INPUT_ELEMENT_VARIABLE, "null"))
        .describedAs("The input element variable is not overwritten with nil")
        .doesNotContain(tuple(VariableIntent.UPDATED, INPUT_ELEMENT_VARIABLE, "null"))
        .describedAs("The input element variable is created from the input collection")
        .contains(
            tuple(VariableIntent.CREATED, INPUT_ELEMENT_VARIABLE, "10"),
            tuple(VariableIntent.CREATED, INPUT_ELEMENT_VARIABLE, "20"),
            tuple(VariableIntent.CREATED, INPUT_ELEMENT_VARIABLE, "30"))
        .describedAs("the output element variable is collected into the output collection")
        // note that the output element refers to a different variable than the job's `result`
        // variable (e.g. 11). So the output collection is expected to collect unchanged values.
        .contains(tuple(VariableIntent.UPDATED, OUTPUT_COLLECTION_VARIABLE, "[10,20,30]"));
  }

  @Test
  public void shouldNotInitializeOutputElementVariableIfSetToLoopCounter() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m ->
                        m.zeebeInputElement(INPUT_ELEMENT_VARIABLE)
                            .zeebeOutputElementExpression("loopCounter"))))
        .deploy();

    // when
    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // note that this completes the jobs with a variable `result`, but these results are not
    // collected  because the output element is set to `loopCounter` instead of `result`.
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.variableRecords()
                .limit(
                    v ->
                        v.getIntent() == VariableIntent.UPDATED
                            && v.getValue().getName().equals(OUTPUT_COLLECTION_VARIABLE)
                            && v.getValue().getValue().equals("[1,2,3]")))
        .extracting(Record::getIntent, r -> r.getValue().getName(), r -> r.getValue().getValue())
        .describedAs("The output element variable is not nil initialized")
        // note that output element expression is set to `loopCounter`, so we assert that
        // the output element var is not nil initialized by checking the `loopCounter`'s value
        .doesNotContain(tuple(VariableIntent.CREATED, "loopCounter", "null"))
        .describedAs("The loopCounter variable is not overwritten with nil")
        .doesNotContain(tuple(VariableIntent.UPDATED, "loopCounter", "null"))
        .describedAs("The loopCounter variable is directly created")
        .contains(
            tuple(VariableIntent.CREATED, "loopCounter", "1"),
            tuple(VariableIntent.CREATED, "loopCounter", "2"),
            tuple(VariableIntent.CREATED, "loopCounter", "3"));
  }

  @Test
  public void shouldSetEmptyOutputCollectionIfSkip() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, List.of())
            .create();

    // then
    final var variableRecord =
        RecordingExporter.variableRecords()
            .withName(OUTPUT_COLLECTION_VARIABLE)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    assertThat(variableRecord.getValue()).hasValue("[]");
  }

  @Test
  public void shouldIgnoreOutputCollectionVariableIfNotDefined() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(
                    m -> m.zeebeOutputCollection(null).zeebeOutputElementExpression(null))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withScopeKey(processInstanceKey))
        .extracting(r -> r.getValue().getName())
        .doesNotContain(OUTPUT_COLLECTION_VARIABLE);
  }

  @Test
  public void shouldNotPropagateOutputElementVariable() {
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withScopeKey(processInstanceKey))
        .extracting(r -> r.getValue().getName())
        .doesNotContain(OUTPUT_ELEMENT_EXPRESSION);
  }

  @Test
  public void shouldSetLoopCounterVariable() {
    // given
    ENGINE.deployment().withXmlResource(process(miBuilder)).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    final var elementInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(ELEMENT_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .limit(3)
            .map(Record::getKey)
            .collect(Collectors.toList());

    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withName("loopCounter"))
        .extracting(Record::getValue)
        .extracting(v -> tuple(v.getScopeKey(), v.getValue()))
        .containsExactly(
            tuple(elementInstanceKeys.get(0), "1"),
            tuple(elementInstanceKeys.get(1), "2"),
            tuple(elementInstanceKeys.get(2), "3"));
    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withName(INPUT_ELEMENT_VARIABLE))
        .extracting(Record::getValue)
        .extracting(v -> tuple(v.getScopeKey(), v.getValue()))
        .containsExactly(
            tuple(elementInstanceKeys.get(0), INPUT_COLLECTION.get(0).toString()),
            tuple(elementInstanceKeys.get(1), INPUT_COLLECTION.get(1).toString()),
            tuple(elementInstanceKeys.get(2), INPUT_COLLECTION.get(2).toString()));
  }

  @Test
  public void shouldCompleteBodyWhenCompleteConditionAccessNumberOfInstancesEvaluateTrue() {
    // given
    int completedJobs = 2;
    String completionCondition = "= numberOfInstances = 2";
    if ("parallel".equals(loopCharacteristics)) {
      completionCondition = "= numberOfInstances = 3";
      completedJobs = 1;
    }
    final String finalCompletionCondition = completionCondition;
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(finalCompletionCondition))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    if ("parallel".equals(loopCharacteristics)) {
      // after 1 has completed, the others must be terminated
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("all non-completed service tasks have terminated")
          .isEqualTo(2);
    } else {
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("only 2 out of 3 sequential service tasks has activated")
          .isEqualTo(2);
    }
  }

  @Test
  public void shouldCompleteBodyWhenCompleteConditionAccessNumberOfActiveInstancesEvaluateTrue() {
    // given
    int completedJobs = 1;
    String completionCondition = "= numberOfActiveInstances = 0";
    if ("parallel".equals(loopCharacteristics)) {
      completedJobs = 2;
      completionCondition = "= numberOfActiveInstances = 1";
    }
    final String finalCompletionCondition = completionCondition;
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(finalCompletionCondition))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    if ("parallel".equals(loopCharacteristics)) {
      // after 2 has completed, the others must be terminated
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("all non-completed service tasks have terminated")
          .isEqualTo(1);
    } else {
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("only 1 out of 3 sequential service tasks has activated")
          .isEqualTo(1);
    }
  }

  @Test
  public void
      shouldCompleteBodyWhenCompleteConditionAccessNumberOfCompletedInstancesEvaluateTrue() {
    // given
    ENGINE
        .deployment()
        .withXmlResource(
            process(
                miBuilder.andThen(m -> m.completionCondition("= numberOfCompletedInstances = 2"))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    final int completedJobs = 2;
    completeJobs(processInstanceKey, completedJobs);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withElementId(ELEMENT_ID))
        .extracting(r -> tuple(r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.COMPLETE_ELEMENT),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETING),
            tuple(BpmnElementType.MULTI_INSTANCE_BODY, ProcessInstanceIntent.ELEMENT_COMPLETED));

    if ("parallel".equals(loopCharacteristics)) {
      // after 2 has completed, the others must be terminated
      final var expectedNumberOfTerminatedServiceTasks = INPUT_COLLECTION.size() - completedJobs;
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("all non-completed service tasks have terminated")
          .isEqualTo(expectedNumberOfTerminatedServiceTasks);
    } else {
      assertThat(
              RecordingExporter.records()
                  .betweenProcessInstance(processInstanceKey)
                  .processInstanceRecords()
                  .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATED)
                  .withElementType(BpmnElementType.SERVICE_TASK)
                  .count())
          .describedAs("only 2 out of 3 sequential service tasks has activated")
          .isEqualTo(2);
    }
  }

  @Test
  public void shouldApplyInputMapping() {
    // given
    final ServiceTask task = process(miBuilder).getModelElementById(ELEMENT_ID);
    final var process =
        task.builder()
            .zeebeInputExpression(INPUT_ELEMENT_VARIABLE, "x")
            .zeebeInputExpression("loopCounter", "y")
            .done();

    ENGINE.deployment().withXmlResource(process).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    final var elementInstanceKeys =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(ELEMENT_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .limit(3)
            .map(Record::getKey)
            .collect(Collectors.toList());

    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey))
        .extracting(Record::getValue)
        .extracting(v -> tuple(v.getScopeKey(), v.getName(), v.getValue()))
        .contains(
            tuple(elementInstanceKeys.get(0), "x", JsonUtil.toJson(INPUT_COLLECTION.get(0))),
            tuple(elementInstanceKeys.get(0), "y", "1"),
            tuple(elementInstanceKeys.get(1), "x", JsonUtil.toJson(INPUT_COLLECTION.get(1))),
            tuple(elementInstanceKeys.get(1), "y", "2"),
            tuple(elementInstanceKeys.get(2), "x", JsonUtil.toJson(INPUT_COLLECTION.get(2))),
            tuple(elementInstanceKeys.get(2), "y", "3"));
  }

  @Test
  public void shouldApplyOutputMapping() {
    // given
    final ServiceTask task = process(miBuilder).getModelElementById(ELEMENT_ID);
    final var process =
        task.builder()
            .zeebeOutputExpression(
                "loopCounter", OUTPUT_ELEMENT_EXPRESSION) // overrides the variable
            .zeebeOutputExpression("loopCounter", "global") // propagates to root scope
            .done();

    ENGINE.deployment().withXmlResource(process).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.variableRecords()
                .withScopeKey(processInstanceKey)
                .withName(OUTPUT_COLLECTION_VARIABLE)
                .getFirst()
                .getValue())
        .hasValue("[1,2,3]");

    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withName("global"))
        .extracting(Record::getValue)
        .extracting(v -> tuple(v.getScopeKey(), v.getValue()))
        .containsExactly(
            tuple(processInstanceKey, "1"),
            tuple(processInstanceKey, "2"),
            tuple(processInstanceKey, "3"));
  }

  @Test
  public void shouldOverwriteRootVariableWhenInstancesCompleteWithoutOutputMapping() {
    // given: a bare multi-instance with NO outputElement/outputCollection configured (unlike
    // process(miBuilder), which pre-seeds a local nil "result" per iteration and would shadow
    // this entirely) - so each job's raw "result" payload has nothing local to update and
    // independently walks all the way up to the root via the default merge-to-root rule
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent()
            .serviceTask(
                ELEMENT_ID,
                t ->
                    t.zeebeJobType(jobType)
                        .multiInstance(
                            m -> {
                              m.zeebeInputCollectionExpression(INPUT_COLLECTION_EXPRESSION)
                                  .zeebeInputElement(INPUT_ELEMENT_VARIABLE);
                              miBuilder.accept(m);
                            }))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(process).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then: only the LAST completer's value survives at the root scope - the others were
    // silently overwritten there, not merged into a collection of their own
    assertThat(
            RecordingExporter.variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withScopeKey(processInstanceKey)
                .withName(OUTPUT_ELEMENT_EXPRESSION)
                .limit(OUTPUT_COLLECTION.size()))
        .extracting(Record::getIntent, r -> r.getValue().getValue())
        .containsExactly(
            tuple(VariableIntent.CREATED, JsonUtil.toJson(OUTPUT_COLLECTION.get(0))),
            tuple(VariableIntent.UPDATED, JsonUtil.toJson(OUTPUT_COLLECTION.get(1))),
            tuple(VariableIntent.UPDATED, JsonUtil.toJson(OUTPUT_COLLECTION.get(2))));
  }

  @Test
  public void shouldPropagatePartiallyNullOutputCollectionWhenParallelInstancesAreCancelled() {
    assumeTrue(
        "cancelling remaining active instances only applies to parallel multi-instance",
        "parallel".equals(loopCharacteristics));

    // given: completing the FIRST instance satisfies the completion condition, so the other two
    // are cancelled before ever writing their own outputElement value
    final var variables = Map.of(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION, "x", true);
    ENGINE
        .deployment()
        .withXmlResource(
            process(miBuilder.andThen(m -> m.completionCondition(COMPLETION_CONDITION_EXPRESSION))))
        .deploy();

    // when
    final long processInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(PROCESS_ID).withVariables(variables).create();
    completeJobs(processInstanceKey, 1);

    // then: the cancelled iterations leave null slots - the partially-null collection still
    // propagates to the parent scope
    assertThat(
            RecordingExporter.variableRecords()
                .withScopeKey(processInstanceKey)
                .withName(OUTPUT_COLLECTION_VARIABLE)
                .getFirst()
                .getValue())
        .hasValue("[11,null,null]");
  }

  @Test
  public void shouldExportLoopCounterViaOutputMappingThenLiftIntoOutputCollection() {
    // given: an output mapping on the MI task reads the engine-managed loopCounter into its own
    // inner scope; outputElement/outputCollection then lifts it into the body's array -
    // two distinct hops
    final BpmnModelInstance process =
        Bpmn.createExecutableProcess(PROCESS_ID)
            .startEvent()
            .serviceTask(
                ELEMENT_ID,
                t ->
                    t.zeebeJobType(jobType)
                        .zeebeOutputExpression("loopCounter", "iteration")
                        .multiInstance(
                            m -> {
                              m.zeebeInputCollectionExpression(INPUT_COLLECTION_EXPRESSION)
                                  .zeebeInputElement(INPUT_ELEMENT_VARIABLE)
                                  .zeebeOutputElementExpression("iteration")
                                  .zeebeOutputCollection("iterations");
                              miBuilder.accept(m);
                            }))
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(process).deploy();

    // when
    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then: "iteration" never reaches the root directly - the output mapping stays local to the
    // inner instance
    assertThat(
            RecordingExporter.<Boolean>expectNoMatchingRecords(
                records ->
                    records
                        .variableRecords()
                        .withProcessInstanceKey(processInstanceKey)
                        .withScopeKey(processInstanceKey)
                        .withName("iteration")
                        .exists()))
        .isFalse();

    // and: outputElement/outputCollection still lifts each inner "iteration" into the body scope
    assertThat(
            RecordingExporter.variableRecords()
                .withScopeKey(processInstanceKey)
                .withName("iterations")
                .getFirst()
                .getValue())
        .hasValue("[1,2,3]");
  }

  @Test
  public void shouldShadowOuterLoopCounterWithInnerOneInNestedMultiInstance() {
    // given: an outer MI sub-process (2 iterations) containing an inner MI task (2 iterations);
    // the inner task's own output mapping reads "loopCounter" and must see the INNER value,
    // resetting every outer iteration rather than continuing to count up
    final var processId = "processId";
    final var jobType = "nestedMiJobType";
    final var process =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .subProcess(
                "outer",
                outer ->
                    outer
                        .multiInstance(
                            m ->
                                m.sequential()
                                    .zeebeInputCollectionExpression("=[1,2]")
                                    .zeebeInputElement("outerItem"))
                        .embeddedSubProcess()
                        .startEvent()
                        .serviceTask(
                            "inner",
                            t ->
                                t.zeebeJobType(jobType)
                                    .zeebeOutputExpression("loopCounter", "seenLoopCounter")
                                    .multiInstance(
                                        m ->
                                            m.sequential()
                                                .zeebeInputCollectionExpression("=[1,2]")
                                                .zeebeInputElement("innerItem")
                                                .zeebeOutputElementExpression("seenLoopCounter")
                                                .zeebeOutputCollection("innerSeen")))
                        .endEvent())
            .endEvent()
            .done();
    ENGINE.deployment().withXmlResource(process).deploy();

    // when: 2 outer iterations x 2 inner iterations = 4 jobs, completed in order
    final long processInstanceKey = ENGINE.processInstance().ofBpmnProcessId(processId).create();
    for (int i = 0; i < 4; i++) {
      ENGINE
          .jobs()
          .withType(jobType)
          .withMaxJobsToActivate(1)
          .activate()
          .getValue()
          .getJobKeys()
          .forEach(jobKey -> ENGINE.job().withKey(jobKey).complete());
    }

    // then: each outer iteration's inner MI sees loopCounter reset to 1, 2 - not 1, 2, 3, 4.
    // outputCollection is pre-sized with null slots, so the first inner completion
    // fills index 0 ("[1,null]") before the second fills index 1 ("[1,2]")
    assertThat(
            RecordingExporter.variableRecords(VariableIntent.UPDATED)
                .withProcessInstanceKey(processInstanceKey)
                .withName("innerSeen")
                .limit(4))
        .extracting(r -> r.getValue().getValue())
        .containsExactly("[1,null]", "[1,2]", "[1,null]", "[1,2]");
  }

  @Test
  public void shouldActivateSequentialInnerInstanceInOwnInstanceAfterOtherInstanceStarted() {
    assumeTrue(
        "interleaving with another instance only applies to sequential multi-instance",
        "sequential".equals(loopCharacteristics));

    // given
    final String sequentialProcessId = Strings.newRandomValidBpmnId();
    final String otherProcessId = Strings.newRandomValidBpmnId();
    final String sequentialType = jobType + "-sequential";
    final String otherType = jobType + "-other";
    ENGINE
        .deployment()
        .withXmlResource(
            "sequential.bpmn",
            Bpmn.createExecutableProcess(sequentialProcessId)
                .startEvent()
                .serviceTask(
                    "task",
                    t ->
                        t.zeebeJobType(sequentialType)
                            .multiInstance(
                                m -> m.sequential().zeebeInputCollectionExpression("[1,2]")))
                .endEvent()
                .done())
        .withXmlResource(
            "other.bpmn",
            Bpmn.createExecutableProcess(otherProcessId)
                .startEvent()
                .serviceTask("other-task", t -> t.zeebeJobType(otherType))
                .endEvent()
                .done())
        .deploy();
    final long sequentialInstanceKey =
        ENGINE.processInstance().ofBpmnProcessId(sequentialProcessId).create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(sequentialInstanceKey)
        .await();
    final long otherInstanceKey = ENGINE.processInstance().ofBpmnProcessId(otherProcessId).create();
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(otherInstanceKey)
        .await();

    // when
    ENGINE.job().ofInstance(sequentialInstanceKey).withType(sequentialType).complete();

    // then the next inner instance belongs to the sequential process instance
    final List<Record<JobRecordValue>> jobs =
        RecordingExporter.jobRecords(JobIntent.CREATED).withType(sequentialType).limit(2).asList();
    assertThat(jobs).hasSize(2);
    assertThat(jobs)
        .extracting(r -> r.getValue().getProcessInstanceKey())
        .containsOnly(sequentialInstanceKey);
    assertThat(jobs)
        .extracting(r -> r.getValue().getBpmnProcessId())
        .containsOnly(sequentialProcessId);
  }

  @Test
  public void shouldTriggerInterruptingBoundaryEvent() {
    // given
    final ServiceTask task = process(miBuilder).getModelElementById(ELEMENT_ID);
    final var process =
        task.builder()
            .boundaryEvent("boundary-event", b -> b.cancelActivity(true).message(MESSAGE_BUILDER))
            .sequenceFlowId("to-canceled")
            .endEvent("canceled")
            .done();

    ENGINE.deployment().withXmlResource(process).deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariables(
                Map.of(
                    INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION,
                    MESSAGE_CORRELATION_KEY_VARIABLE, MESSAGE_CORRELATION_KEY))
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size() - 1);

    // make sure message subcription is opened, before publishing
    RecordingExporter.messageSubscriptionRecords(MessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE
        .message()
        .withName(MESSAGE_NAME)
        .withCorrelationKey(MESSAGE_CORRELATION_KEY)
        .withTimeToLive(0) // must be 0 because engine is re-used in tests
        .publish();

    // then
    assertThat(
            RecordingExporter.messageSubscriptionRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limit(5))
        .extracting(Record::getIntent)
        .containsExactly(
            MessageSubscriptionIntent.CREATE,
            MessageSubscriptionIntent.CREATED,
            MessageSubscriptionIntent.CORRELATING,
            MessageSubscriptionIntent.CORRELATE,
            MessageSubscriptionIntent.CORRELATED);

    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted())
        .extracting(
            r ->
                tuple(
                    r.getValue().getElementId(), r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(
                ELEMENT_ID,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.TERMINATE_ELEMENT),
            tuple(
                ELEMENT_ID,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_TERMINATING),
            tuple(
                ELEMENT_ID,
                BpmnElementType.SERVICE_TASK,
                ProcessInstanceIntent.ELEMENT_TERMINATING),
            tuple(
                ELEMENT_ID, BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_TERMINATED),
            tuple(
                ELEMENT_ID,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_TERMINATED),
            tuple(
                "to-canceled",
                BpmnElementType.SEQUENCE_FLOW,
                ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN),
            tuple("canceled", BpmnElementType.END_EVENT, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(PROCESS_ID, BpmnElementType.PROCESS, ProcessInstanceIntent.ELEMENT_COMPLETED));

    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .variableRecords()
                .withScopeKey(processInstanceKey))
        .extracting(r -> r.getValue().getName())
        .doesNotContain(OUTPUT_COLLECTION_VARIABLE);
  }

  @Test
  public void shouldTriggerNonInterruptingBoundaryEvent() {
    // given
    final ServiceTask task = process(miBuilder).getModelElementById(ELEMENT_ID);
    final var process =
        task.builder()
            .boundaryEvent("boundary-event", b -> b.cancelActivity(false).message(MESSAGE_BUILDER))
            .sequenceFlowId("to-notified")
            .endEvent("notified")
            .done();

    ENGINE.deployment().withXmlResource(process).deploy();

    final long processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariables(
                Map.of(
                    INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION,
                    MESSAGE_CORRELATION_KEY_VARIABLE, MESSAGE_CORRELATION_KEY))
            .create();

    completeJobs(processInstanceKey, INPUT_COLLECTION.size() - 1);

    // make sure message subscription is opened, before publishing
    RecordingExporter.messageSubscriptionRecords(MessageSubscriptionIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .await();

    // when
    ENGINE
        .message()
        .withName(MESSAGE_NAME)
        .withCorrelationKey(MESSAGE_CORRELATION_KEY)
        .withTimeToLive(0) // must be 0 because engine is re-used in tests
        .publish();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limit(r -> r.getValue().getBpmnElementType() == BpmnElementType.END_EVENT))
        .extracting(
            r ->
                tuple(
                    r.getValue().getElementId(), r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple(
                "to-notified",
                BpmnElementType.SEQUENCE_FLOW,
                ProcessInstanceIntent.SEQUENCE_FLOW_TAKEN),
            tuple("notified", BpmnElementType.END_EVENT, ProcessInstanceIntent.ACTIVATE_ELEMENT));

    // and
    completeJobs(processInstanceKey, 1);

    assertThat(
            RecordingExporter.messageSubscriptionRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limit(7))
        .extracting(Record::getIntent)
        .containsExactly(
            MessageSubscriptionIntent.CREATE,
            MessageSubscriptionIntent.CREATED,
            MessageSubscriptionIntent.CORRELATING,
            MessageSubscriptionIntent.CORRELATE,
            MessageSubscriptionIntent.CORRELATED,
            MessageSubscriptionIntent.DELETE,
            MessageSubscriptionIntent.DELETED);

    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted())
        .extracting(
            r ->
                tuple(
                    r.getValue().getElementId(), r.getValue().getBpmnElementType(), r.getIntent()))
        .containsSubsequence(
            tuple("notified", BpmnElementType.END_EVENT, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(
                ELEMENT_ID, BpmnElementType.SERVICE_TASK, ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(
                ELEMENT_ID,
                BpmnElementType.MULTI_INSTANCE_BODY,
                ProcessInstanceIntent.ELEMENT_COMPLETED),
            tuple(PROCESS_ID, BpmnElementType.PROCESS, ProcessInstanceIntent.ELEMENT_COMPLETED));
  }

  @Test // Regression test for https://github.com/camunda/camunda/issues/31837
  public void shouldCompleteWhenRemovingVariableFromInputCollectionDuringProcessing() {
    // given
    final var process = process(miBuilder);

    ENGINE.deployment().withXmlResource(process).deploy();

    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // when
    final var miBodyKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(ELEMENT_ID)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .getFirst()
            .getKey();
    final var updatedInputCollection = new ArrayList<>(INPUT_COLLECTION);
    updatedInputCollection.removeLast();
    ENGINE
        .variables()
        .ofScope(miBodyKey)
        .withDocument(Map.of(INPUT_COLLECTION_EXPRESSION, updatedInputCollection))
        .update();
    // As the original input collection is stored in state, we should have the original input
    // collection size of jobs to complete.
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .filterRootScope()
                .limitToProcessInstanceCompleted())
        .extracting(Record::getIntent)
        .containsExactly(ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  @Test // Regression test for https://github.com/camunda/camunda/issues/31837
  public void shouldCompleteWhenAddingVariableFromInputCollectionDuringProcessing() {
    // given
    final var process = process(miBuilder);

    ENGINE.deployment().withXmlResource(process).deploy();

    final var processInstanceKey =
        ENGINE
            .processInstance()
            .ofBpmnProcessId(PROCESS_ID)
            .withVariable(INPUT_COLLECTION_EXPRESSION, INPUT_COLLECTION)
            .create();

    // when
    final var miBodyKey =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(ELEMENT_ID)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .getFirst()
            .getKey();
    final var updatedInputCollection = new ArrayList<>(INPUT_COLLECTION);
    updatedInputCollection.add(40);
    ENGINE
        .variables()
        .ofScope(miBodyKey)
        .withDocument(Map.of(INPUT_COLLECTION_EXPRESSION, updatedInputCollection))
        .update();
    // As the original input collection is stored in state, we should have the original input
    // collection size of jobs to complete.
    completeJobs(processInstanceKey, INPUT_COLLECTION.size());

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .filterRootScope()
                .limitToProcessInstanceCompleted())
        .extracting(Record::getIntent)
        .containsExactly(ProcessInstanceIntent.ELEMENT_COMPLETED);
  }

  private void completeJobs(final long processInstanceKey, final int count) {
    final Function<Integer, Object> defaultResultProvider = OUTPUT_COLLECTION::get;
    completeJobs(processInstanceKey, count, defaultResultProvider);
  }

  private void completeJobs(
      final long processInstanceKey,
      final int count,
      final Function<Integer, Object> resultProvider) {
    IntStream.range(0, count)
        .forEach(
            i -> {
              assertThat(
                      RecordingExporter.jobRecords(JobIntent.CREATED)
                          .withProcessInstanceKey(processInstanceKey)
                          .skip(i)
                          .exists())
                  .describedAs("Expected job %d/%d to be created", (i + 1), count)
                  .isTrue();

              final var jobBatch =
                  ENGINE.jobs().withType(jobType).withMaxJobsToActivate(1).activate().getValue();

              jobBatch
                  .getJobKeys()
                  .forEach(
                      jobKey ->
                          ENGINE
                              .job()
                              .withKey(jobKey)
                              .withVariable(OUTPUT_ELEMENT_EXPRESSION, resultProvider.apply(i))
                              .complete());
            });
  }
}
