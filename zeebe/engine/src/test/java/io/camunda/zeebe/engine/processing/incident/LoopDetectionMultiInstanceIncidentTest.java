/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.processing.incident;

import static io.camunda.zeebe.engine.processing.incident.IncidentHelper.assertIncidentCreated;
import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.record.Assertions;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.IncidentIntent;
import io.camunda.zeebe.protocol.record.intent.JobIntent;
import io.camunda.zeebe.protocol.record.intent.MultiInstanceIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceBatchIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceIntent;
import io.camunda.zeebe.protocol.record.value.BpmnElementType;
import io.camunda.zeebe.protocol.record.value.ErrorType;
import io.camunda.zeebe.protocol.record.value.IncidentRecordValue;
import io.camunda.zeebe.protocol.record.value.JobRecordValue;
import io.camunda.zeebe.protocol.record.value.ProcessInstanceRecordValue;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import org.awaitility.Awaitility;
import org.junit.Rule;
import org.junit.Test;

/**
 * Verifies that the loop-detection mechanism raises an incident when a multi-instance (MI) element
 * activates more child instances than {@code maxElementActivationCount}.
 *
 * <p>Parallel MI spawns children until the activation threshold is exceeded; the incident is raised
 * on the child activation that crosses it and the remaining children are not spawned. When the body
 * is re-activated in a loop and the cumulative child count crosses the threshold, the incident
 * fires on the child activation that crosses it — the same way sequential MI counts its children
 * one-by-one.
 */
public final class LoopDetectionMultiInstanceIncidentTest {

  private static final int MAX_ACTIVATIONS = 4;
  private static final int RETRY_COOLDOWN = 3;

  /**
   * Parallel MI: a collection strictly larger than {@code MAX_ACTIVATIONS} is blocked wholesale by
   * the batch guard on the body.
   */
  private static final int LARGE_COLLECTION_SIZE = MAX_ACTIVATIONS + 1; // = 5

  /**
   * Parallel MI loop: a collection that fits within {@code MAX_ACTIVATIONS} (so the batch guard
   * does not block) that is re-activated in a loop until the cumulative child count crosses the
   * threshold.
   */
  private static final int LOOP_COLLECTION_SIZE = 3;

  private static final String PARALLEL_PROCESS_ID = "parallel-mi-process";
  private static final String PARALLEL_LOOP_PROCESS_ID = "parallel-mi-loop-process";
  private static final String SEQUENTIAL_PROCESS_ID = "sequential-mi-loop-process";
  private static final String TASK_ID = "mi-task";
  private static final String GATEWAY_ID = "loop-gateway";
  private static final String JOB_TYPE = "mi-job";

  @Rule
  public final RecordingExporterTestWatcher recordingExporterTestWatcher =
      new RecordingExporterTestWatcher();

  @Rule
  public final EngineRule engine =
      EngineRule.singlePartition()
          .withEngineConfig(
              cfg ->
                  cfg.setMaxElementActivationCount(MAX_ACTIVATIONS)
                      .setElementActivationRetryCooldown(RETRY_COOLDOWN));

  // ---------------------------------------------------------------------------
  // BPMN model helpers
  // ---------------------------------------------------------------------------

  /** Straight process: start → parallel MI service task → end. No outer loop. */
  private static BpmnModelInstance parallelMiProcess() {
    return Bpmn.createExecutableProcess(PARALLEL_PROCESS_ID)
        .startEvent()
        .serviceTask(
            TASK_ID,
            t ->
                t.zeebeJobType(JOB_TYPE)
                    .multiInstance(
                        mi ->
                            mi.parallel().zeebeInputCollection("=items").zeebeInputElement("item")))
        .endEvent()
        .done();
  }

  /**
   * Straight process with sequential MI: start → sequential MI service task → end.
   *
   * <p>Sequential MI children activations are counted individually. When the collection size
   * exceeds {@code maxActivations}, the incident fires on the child activation that would exceed
   * the threshold.
   */
  private static BpmnModelInstance sequentialMiLoopingProcess() {
    return Bpmn.createExecutableProcess(SEQUENTIAL_PROCESS_ID)
        .startEvent()
        .serviceTask(
            TASK_ID,
            t ->
                t.zeebeJobType(JOB_TYPE)
                    .multiInstance(
                        mi ->
                            mi.sequential()
                                .zeebeInputCollection("=items")
                                .zeebeInputElement("item")))
        .endEvent()
        .done();
  }

  /**
   * Looping process with a parallel MI: start → parallel MI service task → exclusive gateway that
   * loops back to the MI body. Each loop iteration re-activates the parallel MI and spawns a fresh
   * batch of children, so the shared child-activation counter accumulates across iterations.
   */
  private static BpmnModelInstance parallelMiLoopingProcess() {
    return Bpmn.createExecutableProcess(PARALLEL_LOOP_PROCESS_ID)
        .startEvent()
        .serviceTask(
            TASK_ID,
            t ->
                t.zeebeJobType(JOB_TYPE)
                    .multiInstance(
                        mi ->
                            mi.parallel().zeebeInputCollection("=items").zeebeInputElement("item")))
        .exclusiveGateway(GATEWAY_ID)
        .defaultFlow()
        .connectTo(TASK_ID)
        .done();
  }

  // ---------------------------------------------------------------------------
  // Tests
  // ---------------------------------------------------------------------------

  @Test
  public void shouldCheckEmptyCollectionAfterBeforeAllListenerCompletes() {
    // given
    final String processId = "empty-mi-before-all";
    final String beforeAllJobType = "before-all";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    TASK_ID,
                    task ->
                        task.zeebeJobType(JOB_TYPE)
                            .zeebeBeforeAllExecutionListener(beforeAllJobType)
                            .multiInstance(
                                mi ->
                                    mi.parallel()
                                        .zeebeInputCollectionExpression("=items")
                                        .zeebeInputElement("item")))
                .endEvent()
                .done())
        .deploy();

    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(processId)
            .withVariable("items", List.of())
            .create();

    // when: the listener replaces the initially empty collection
    engine
        .job()
        .ofInstance(processInstanceKey)
        .withType(beforeAllJobType)
        .withVariables(Map.of("items", List.of(1, 2)))
        .complete();
    completeJobs(processInstanceKey, 0, 2);

    // then: collection size is observed after the listener and loop detection is not raised
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withProcessInstanceKey(processInstanceKey)
                .withElementType(BpmnElementType.PROCESS)
                .exists())
        .isTrue();
    assertThat(
            RecordingExporter.records()
                .limit(
                    r ->
                        r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED
                            && r.getKey() == processInstanceKey)
                .incidentRecords()
                .withIntent(IncidentIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .exists())
        .isFalse();
  }

  @Test
  public void shouldResolveAnEmptyBodyLoopWithoutRepeatingCompletedBeforeAllListeners() {
    // given
    final var processId = "empty-mi-before-all-loop";
    final var listenerType = "before-all-empty-loop";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    TASK_ID,
                    task ->
                        task.zeebeJobType(JOB_TYPE)
                            .zeebeBeforeAllExecutionListener(listenerType)
                            .multiInstance(mi -> mi.parallel().zeebeInputCollection("=items")))
                .connectTo(TASK_ID)
                .done())
        .deploy();
    final var processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();
    for (int i = 0; i <= MAX_ACTIVATIONS; i++) {
      final var listener =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(listenerType)
              .skip(i)
              .getFirst();
      engine.job().withKey(listener.getKey()).withVariables(Map.of("items", List.of())).complete();
    }
    final var breach =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
            .getFirst();

    // when
    engine.incident().ofInstance(processInstanceKey).withKey(breach.getKey()).resolve();

    // then
    final var nextListener =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(listenerType)
            .skip(MAX_ACTIVATIONS + 1)
            .getFirst();
    assertThat(nextListener.getValue().getElementInstanceKey())
        .isNotEqualTo(breach.getValue().getElementInstanceKey());
  }

  /**
   * A <b>parallel</b> MI whose collection is larger than {@code maxActivations} is bounded by loop
   * detection: children activate up to the threshold and the incident is raised on the child that
   * crosses it (the {@code (maxActivations + 1)}th) — not on the multi-instance body — and the
   * batch stops there instead of materialising the whole collection. This is intentional and
   * configurable (raise {@code maxElementActivationCount} or set a per-type override for genuinely
   * large collections), not a false positive.
   */
  @Test
  public void shouldRaiseIncidentForParallelMultiInstanceWhenCollectionExceedsMaxActivations() {
    // given
    final List<Integer> items =
        IntStream.rangeClosed(1, LARGE_COLLECTION_SIZE).boxed().collect(Collectors.toList());
    engine.deployment().withXmlResource(parallelMiProcess()).deploy();

    // when: a process instance is created with a collection larger than maxActivations
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // then: incident fires on the child activation that crosses the threshold (the (MAX + 1)th
    // SERVICE_TASK activation), not on the multi-instance body
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    final var activatingRecord =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(TASK_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .skip(MAX_ACTIVATIONS)
            .getFirst();

    assertIncidentCreated(incident, activatingRecord);

    Assertions.assertThat(incident.getValue())
        .hasErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
        .hasProcessInstanceKey(processInstanceKey)
        .hasElementId(TASK_ID);

    assertThat(incident.getValue().getErrorMessage())
        .contains(TASK_ID)
        .contains(String.valueOf(MAX_ACTIVATIONS));
  }

  // ---------------------------------------------------------------------------
  // Tests
  // ---------------------------------------------------------------------------

  /**
   * Baseline: a single non-looping parallel MI with a collection smaller than {@code
   * maxActivations} completes without any incident (body counter = 1 after one run).
   */
  @Test
  public void shouldNotRaiseIncidentBeforeThresholdIsReached() {
    // given
    final List<Integer> items = IntStream.rangeClosed(1, MAX_ACTIVATIONS).boxed().toList();

    engine.deployment().withXmlResource(parallelMiProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();
    // when: complete all jobs (one per item, total = MAX_ACTIVATIONS)
    for (int i = 0; i < MAX_ACTIVATIONS; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .skip(i)
              .getFirst()
              .getKey();
      engine.job().withKey(jobKey).complete();
    }

    // then: process completes successfully, no incident is raised
    RecordingExporter.processInstanceRecords()
        .withProcessInstanceKey(processInstanceKey)
        .limitToProcessInstanceCompleted()
        .getLast();

    assertThat(
            RecordingExporter.records()
                .betweenProcessInstance(processInstanceKey)
                .filter(r -> r.getValueType() == ValueType.INCIDENT)
                .filter(r -> r.getIntent() == IncidentIntent.CREATED)
                .toList())
        .as("no incident before threshold is reached")
        .isEmpty();
  }

  /**
   * A <b>sequential</b> MI with a collection larger than {@code maxActivations} raises a
   * loop-detection incident when activating a child would exceed the threshold.
   *
   * <p>Sequential MI children are counted individually — each child activation increments the
   * counter by 1. When the collection contains more items than {@code maxActivations}, the incident
   * fires on the child that would cause the counter to exceed the threshold.
   *
   * <h2>Numeric example ({@code MAX=4, COLLECTION=5})</h2>
   *
   * <pre>
   * Child 1 activation: count=1
   * Child 2 activation: count=2
   * Child 3 activation: count=3
   * Child 4 activation: count=4 (equals MAX)
   * Child 5 activation: would make count=5 &gt; MAX=4 ← incident fires
   * </pre>
   */
  @Test
  public void shouldRaiseIncidentForSequentialMultiInstanceWhenCollectionExceedsMaxActivations() {
    // given
    final List<Integer> items = IntStream.rangeClosed(1, LARGE_COLLECTION_SIZE).boxed().toList();

    engine.deployment().withXmlResource(sequentialMiLoopingProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(SEQUENTIAL_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // when: complete MAX_ACTIVATIONS sequential child job instances.
    // Sequential MI creates and processes children one at a time.
    // The incident fires when attempting to activate the (MAX_ACTIVATIONS + 1)th child,
    // which would exceed the activation threshold.
    for (int i = 0; i < MAX_ACTIVATIONS; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .skip(i)
              .getFirst()
              .getKey();
      engine.job().withKey(jobKey).complete();
    }

    // then: incident fires when attempting to activate the next sequential child,
    // which would exceed the activation threshold.
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    final var activatingRecord =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(TASK_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .skip(MAX_ACTIVATIONS)
            .getFirst();

    assertIncidentCreated(incident, activatingRecord);

    Assertions.assertThat(incident.getValue())
        .hasErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
        .hasProcessInstanceKey(processInstanceKey)
        .hasElementId(TASK_ID);

    assertThat(incident.getValue().getErrorMessage())
        .contains(TASK_ID)
        .contains(String.valueOf(MAX_ACTIVATIONS));
  }

  /**
   * A <b>parallel</b> MI whose collection fits within {@code maxActivations} (so the batch guard
   * does not block) but which is re-activated in a loop raises the incident on the <b>child</b>
   * activation that pushes the cumulative child count past the threshold — not on the body.
   *
   * <h2>Numeric example ({@code MAX=4, COLLECTION=3})</h2>
   *
   * <pre>
   * Iteration 1: children activate at cumulative counts 1, 2, 3 (all &le; MAX)
   * Iteration 2: child activates at count 4 (equals MAX), then
   *              child activates at count 5 &gt; MAX=4 ← incident fires on this child
   * </pre>
   */
  @Test
  public void shouldRaiseIncidentOnChildWhenParallelMultiInstanceLoopExceedsMaxActivations() {
    // given: a parallel MI whose collection (3) fits within the threshold (4), inside a loop
    final List<Integer> items =
        IntStream.rangeClosed(1, LOOP_COLLECTION_SIZE).boxed().collect(Collectors.toList());
    engine.deployment().withXmlResource(parallelMiLoopingProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_LOOP_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // when: the first iteration's children are completed, so the body loops and re-activates its
    // children, pushing the cumulative child count past the threshold in the second iteration
    for (int i = 0; i < LOOP_COLLECTION_SIZE; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .skip(i)
              .getFirst()
              .getKey();
      engine.job().withKey(jobKey).complete();
    }

    // then: the incident fires on the child activation that crosses the threshold (the 5th child
    // activation overall), not on the multi-instance body
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    final var childActivatingRecord =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementId(TASK_ID)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .skip(MAX_ACTIVATIONS)
            .getFirst();

    assertIncidentCreated(incident, childActivatingRecord);

    Assertions.assertThat(incident.getValue())
        .hasErrorType(ErrorType.EXECUTION_LIMIT_EXCEEDED)
        .hasProcessInstanceKey(processInstanceKey)
        .hasElementId(TASK_ID);

    assertThat(incident.getValue().getErrorMessage())
        .contains(TASK_ID)
        .contains(String.valueOf(MAX_ACTIVATIONS));
  }

  /**
   * A parallel MI with a collection far larger than the threshold activates children only up to the
   * threshold and then stops the batch at the crossing child, instead of activating every child and
   * flooding the instance with one incident per child.
   */
  @Test
  public void shouldStopActivatingChildrenOnceThresholdIsCrossed() {
    // given: a parallel MI whose collection is far larger than the threshold
    final int largeCollectionSize = 50;
    final List<Integer> items =
        IntStream.rangeClosed(1, largeCollectionSize).boxed().collect(Collectors.toList());
    engine.deployment().withXmlResource(parallelMiProcess()).deploy();

    // when: the instance is created, the batch activates children up to the threshold and stops
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // then: the batch finishes early (a single ACTIVATED event) once the threshold is crossed
    RecordingExporter.processInstanceBatchRecords()
        .withProcessInstanceKey(processInstanceKey)
        .limit(r -> r.getIntent() == ProcessInstanceBatchIntent.ACTIVATED)
        .toList();

    // only MAX_ACTIVATIONS + 1 children were activated (the threshold plus the crossing child that
    // carries the incident) — far fewer than the collection size
    final long childActivations =
        RecordingExporter.getRecords().stream()
            .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
            .filter(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .map(Record::getValue)
            .map(ProcessInstanceRecordValue.class::cast)
            .filter(v -> TASK_ID.equals(v.getElementId()))
            .filter(v -> v.getBpmnElementType() == BpmnElementType.SERVICE_TASK)
            .count();
    assertThat(childActivations).isEqualTo(MAX_ACTIVATIONS + 1);
  }

  /**
   * The child that crosses the threshold holds a loop-detection incident; resolving it must let
   * that child proceed (create its job) instead of re-raising the same incident, so the process can
   * be recovered.
   */
  @Test
  public void shouldRecoverChildWhenResolvingItsLoopDetectionIncident() {
    // given: a parallel MI over the threshold activates children up to the threshold, and the
    // crossing child raises its own loop-detection incident
    final List<Integer> items =
        IntStream.rangeClosed(1, LARGE_COLLECTION_SIZE).boxed().collect(Collectors.toList());
    engine.deployment().withXmlResource(parallelMiProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // the crossing child raises the loop-detection incident
    final Record<IncidentRecordValue> childIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when: the child's loop-detection incident is resolved
    engine.incident().ofInstance(processInstanceKey).withKey(childIncident.getKey()).resolve();

    // then: the child recovers and creates its job, so every activated child now has a job
    final var jobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(JOB_TYPE)
            .limit(LARGE_COLLECTION_SIZE)
            .collect(Collectors.toList());
    assertThat(jobs).hasSize(LARGE_COLLECTION_SIZE);
  }

  @Test
  public void shouldResumeParallelBatchBeforeItsActiveChildrenComplete() {
    // given
    final int collectionSize = MAX_ACTIVATIONS + 2;
    final var blocked = startSuspendedBatch(parallelMiProcess());
    final var processInstanceKey = blocked.getValue().getProcessInstanceKey();
    final var childIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when
    engine.incident().ofInstance(processInstanceKey).withKey(childIncident.getKey()).resolve();

    // then
    final var jobs =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(JOB_TYPE)
            .limit(collectionSize)
            .toList();
    for (final var job : jobs) {
      engine.job().withKey(job.getKey()).complete();
    }
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withRecordKey(processInstanceKey)
        .getFirst();
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(collectionSize);
  }

  @Test
  public void shouldResumeWhenModificationTerminatesBlockedChildBeforeSiblingsComplete() {
    // given
    final var blocked = startSuspendedBatch(parallelMiProcess());
    final long processInstanceKey = blocked.getValue().getProcessInstanceKey();

    // when
    engine
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElement(blocked.getKey())
        .modify();

    // then
    awaitRemainingJob(processInstanceKey);
    completeSiblings(processInstanceKey);
    assertRemainingItemProcessed(processInstanceKey);
  }

  @Test
  public void shouldResumeWhenTerminatedBlockedChildLeavesActiveSiblings() {
    // given
    final var blocked = startSuspendedBatch(parallelMiProcess());
    final var processInstanceKey = blocked.getValue().getProcessInstanceKey();

    // when
    engine.writeRecords(
        RecordToWrite.command()
            .key(blocked.getKey())
            .processInstance(ProcessInstanceIntent.TERMINATE_ELEMENT, blocked.getValue()));

    // then
    awaitRemainingJob(processInstanceKey);
    completeSiblings(processInstanceKey);
    assertRemainingItemProcessed(processInstanceKey);
  }

  @Test
  public void shouldTerminateBodyWhenModificationRemovesLastBlockedChild() {
    // given
    final var blocked = startSuspendedBatch(parallelMiProcess());
    final long processInstanceKey = blocked.getValue().getProcessInstanceKey();
    completeSiblings(processInstanceKey);

    // when
    engine
        .processInstance()
        .withInstanceKey(processInstanceKey)
        .modification()
        .terminateElement(blocked.getKey())
        .modify();

    // then
    assertThat(
            RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_TERMINATED)
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceTerminated())
        .extracting(r -> r.getKey())
        .containsExactly(
            blocked.getKey(), blocked.getValue().getFlowScopeKey(), processInstanceKey);
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(MAX_ACTIVATIONS + 1);
  }

  @Test
  public void shouldResumeWhenOnlyBlockedChildIsTerminatedAndBodyStaysActive() {
    // given
    final var blocked = startSuspendedBatch(parallelMiProcess());
    final long processInstanceKey = blocked.getValue().getProcessInstanceKey();
    completeSiblings(processInstanceKey);

    // when: exercise the BPMN child termination callback, which modification bypasses
    engine.writeRecords(
        RecordToWrite.command()
            .key(blocked.getKey())
            .processInstance(ProcessInstanceIntent.TERMINATE_ELEMENT, blocked.getValue()));

    // then
    assertRemainingItemProcessed(processInstanceKey);
  }

  @Test
  public void shouldNotResumeWhenCompletionConditionTerminatesBlockedChild() {
    // given
    final var process =
        Bpmn.createExecutableProcess(PARALLEL_PROCESS_ID)
            .startEvent()
            .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
            .multiInstance(
                mi ->
                    mi.parallel()
                        .zeebeInputCollection("=items")
                        .completionCondition("= numberOfCompletedInstances = " + MAX_ACTIVATIONS))
            .endEvent()
            .done();
    final var blocked = startSuspendedBatch(process);
    final long processInstanceKey = blocked.getValue().getProcessInstanceKey();

    // when
    completeJobs(processInstanceKey, 0, MAX_ACTIVATIONS);

    // then
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED))
        .extracting(r -> r.getKey())
        .containsExactly(blocked.getKey());
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(MAX_ACTIVATIONS + 1);
    final var completionDecision =
        RecordingExporter.multiInstanceRecords(MultiInstanceIntent.COMPLETION_CONDITION_FULFILLED)
            .withRecordKey(blocked.getValue().getFlowScopeKey())
            .getFirst();
    final var terminationBatch =
        RecordingExporter.processInstanceBatchRecords(ProcessInstanceBatchIntent.TERMINATE)
            .withBatchElementInstanceKey(completionDecision.getKey())
            .getFirst();
    assertThat(completionDecision.getPosition()).isLessThan(terminationBatch.getPosition());
  }

  @Test
  public void shouldUseFullCollectionSizeInParallelCompletionCondition() {
    // given: five of six items have activated, and the fifth item has an incident
    final var process =
        Bpmn.createExecutableProcess(PARALLEL_PROCESS_ID)
            .startEvent()
            .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
            .multiInstance(
                mi ->
                    mi.parallel()
                        .zeebeInputCollection("=items")
                        .completionCondition(
                            "= numberOfCompletedInstances / numberOfInstances >= 0.8"))
            .endEvent()
            .done();
    final var blocked = startSuspendedBatch(process);
    final var processInstanceKey = blocked.getValue().getProcessInstanceKey();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when: four completions must not terminate the fifth child (four of six is below 80%)
    completeSiblings(processInstanceKey);
    engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    final var lastJob =
        RecordingExporter.jobRecords(JobIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .withType(JOB_TYPE)
            .skip(MAX_ACTIVATIONS + 1)
            .getFirst();
    completeJobs(processInstanceKey, MAX_ACTIVATIONS, 1);

    // then: completing the fifth item reaches 80% and terminates the sixth
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_COMPLETED)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .hasSize(MAX_ACTIVATIONS + 1);
    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_TERMINATED)
                .withElementType(BpmnElementType.SERVICE_TASK))
        .extracting(Record::getKey)
        .containsExactly(lastJob.getValue().getElementInstanceKey());
  }

  @Test
  public void shouldCountUnstartedItemsAsActiveInParallelCompletionCondition() {
    // given
    final var process =
        Bpmn.createExecutableProcess(PARALLEL_PROCESS_ID)
            .startEvent()
            .serviceTask(TASK_ID, t -> t.zeebeJobType(JOB_TYPE))
            .multiInstance(
                mi ->
                    mi.parallel()
                        .zeebeInputCollection("=items")
                        .zeebeInputElement("item")
                        .completionCondition(
                            "= numberOfActiveInstances = 1 and numberOfCompletedInstances = "
                                + MAX_ACTIVATIONS))
            .endEvent()
            .done();
    final var blocked = startSuspendedBatch(process);
    final var processInstanceKey = blocked.getValue().getProcessInstanceKey();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when
    completeSiblings(processInstanceKey);
    engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    completeJobs(processInstanceKey, MAX_ACTIVATIONS, 1);

    // then
    final var nextJobOrCompletion =
        RecordingExporter.records()
            .limit(
                r ->
                    (r.getIntent() == JobIntent.CREATED
                            && r.getValue() instanceof final JobRecordValue job
                            && job.getProcessInstanceKey() == processInstanceKey
                            && job.getType().equals(JOB_TYPE)
                            && job.getElementInstanceKey() > blocked.getKey())
                        || (r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED
                            && r.getKey() == processInstanceKey))
            .getLast();
    assertThat(nextJobOrCompletion.getIntent()).isEqualTo(JobIntent.CREATED);
    engine.job().withKey(nextJobOrCompletion.getKey()).complete();
    RecordingExporter.processInstanceRecords()
        .withProcessInstanceKey(processInstanceKey)
        .limitToProcessInstanceCompleted()
        .getLast();
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(MAX_ACTIVATIONS + 2);
  }

  private Record<ProcessInstanceRecordValue> startSuspendedBatch(final BpmnModelInstance process) {
    engine.deployment().withXmlResource(process).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", IntStream.rangeClosed(1, MAX_ACTIVATIONS + 2).boxed().toList())
            .create();
    final var incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    final var batch =
        RecordingExporter.processInstanceBatchRecords(ProcessInstanceBatchIntent.ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(batch.getValue().getIndex()).isEqualTo(1);
    return RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .withRecordKey(incident.getValue().getElementInstanceKey())
        .getFirst();
  }

  private void completeSiblings(final long processInstanceKey) {
    completeJobs(processInstanceKey, 0, MAX_ACTIVATIONS);
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.SERVICE_TASK)
        .skip(MAX_ACTIVATIONS - 1)
        .getFirst();
  }

  private void awaitRemainingJob(final long processInstanceKey) {
    RecordingExporter.jobRecords(JobIntent.CREATED)
        .withProcessInstanceKey(processInstanceKey)
        .withType(JOB_TYPE)
        .skip(MAX_ACTIVATIONS)
        .getFirst();
  }

  private void assertRemainingItemProcessed(final long processInstanceKey) {
    completeJobs(processInstanceKey, MAX_ACTIVATIONS, 1);
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withRecordKey(processInstanceKey)
        .getFirst();
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(MAX_ACTIVATIONS + 2);
    assertThat(
            RecordingExporter.variableRecords()
                .withProcessInstanceKey(processInstanceKey)
                .withName("item")
                .skip(MAX_ACTIVATIONS + 1)
                .getFirst()
                .getValue()
                .getValue())
        .isEqualTo(String.valueOf(MAX_ACTIVATIONS + 2));
  }

  /**
   * The child-activation counter is shared across body instances, so a parallel MI that is
   * re-entered in a loop after the threshold was crossed starts with an exceeded counter. The new
   * body instance must still spawn its first child; otherwise no child exists to complete and drive
   * the remaining items, and the body stays active forever.
   *
   * <h2>Numeric example ({@code MAX=4, COLLECTION=3})</h2>
   *
   * <pre>
   * Pass 1: children at counts 1, 2, 3
   * Pass 2: children at counts 4, 5 (incident, batch stops); count 6 drained after completion
   * Pass 3: counter is already 6 &gt; MAX, but the first child must still be activated
   * </pre>
   */
  @Test
  public void shouldActivateFirstChildWhenParallelMiIsReenteredAfterThresholdWasExceeded() {
    // given
    final List<Integer> items = IntStream.rangeClosed(1, LOOP_COLLECTION_SIZE).boxed().toList();
    engine.deployment().withXmlResource(parallelMiLoopingProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_LOOP_PROCESS_ID)
            .withVariable("items", items)
            .create();

    // pass 1 completes without incident
    completeJobs(processInstanceKey, 0, LOOP_COLLECTION_SIZE);

    // pass 2 crosses the threshold; resolve the incident and complete all its children
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    completeJobs(processInstanceKey, LOOP_COLLECTION_SIZE, LOOP_COLLECTION_SIZE);

    // when: the body is re-entered a third time, with the counter already above the threshold
    final List<Record<ProcessInstanceRecordValue>> bodyActivations =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATED)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.MULTI_INSTANCE_BODY)
            .limit(3)
            .toList();
    final long thirdBodyKey = bodyActivations.get(2).getKey();

    // then: the third body instance activates a child instead of silently stalling
    final Record<ProcessInstanceRecordValue> firstChildOfThirdPass =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .withFlowScopeKey(thirdBodyKey)
            .getFirst();
    assertThat(firstChildOfThirdPass).isNotNull();
  }

  /**
   * Beyond the threshold the parallel MI keeps activating children in batches: each batch activates
   * up to {@code RETRY_COOLDOWN} children and ends on the child that raises the next incident,
   * instead of falling back to one child at a time.
   *
   * <h2>Numeric example ({@code MAX=4, COOLDOWN=3, COLLECTION=10})</h2>
   *
   * <pre>
   * Batch 1: children at counts 1..5, incident on 5 (first breach), batch ends
   * Batch 2: children at counts 6, 7, 8 activated together, incident on 8, batch ends
   * </pre>
   */
  @Test
  public void shouldActivateUpToRetryCooldownChildrenPerBatchBeyondThreshold() {
    // given
    final int collectionSize = 10;
    final List<Integer> items = IntStream.rangeClosed(1, collectionSize).boxed().toList();
    engine.deployment().withXmlResource(parallelMiProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();

    final Record<IncidentRecordValue> firstIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    engine.incident().ofInstance(processInstanceKey).withKey(firstIncident.getKey()).resolve();

    // when: all children of the first batch complete
    completeJobs(processInstanceKey, 0, MAX_ACTIVATIONS + 1);

    // then: the next batch activates RETRY_COOLDOWN children and raises an incident on the last one
    final Record<IncidentRecordValue> secondIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst();
    final var crossingChild =
        RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .withProcessInstanceKey(processInstanceKey)
            .withElementType(BpmnElementType.SERVICE_TASK)
            .skip(MAX_ACTIVATIONS + RETRY_COOLDOWN)
            .getFirst();
    assertIncidentCreated(secondIncident, crossingChild);

    // the other children of that batch are active concurrently (jobs created, none completed yet)
    assertThat(
            RecordingExporter.jobRecords(JobIntent.CREATED)
                .withProcessInstanceKey(processInstanceKey)
                .withType(JOB_TYPE)
                .limit(MAX_ACTIVATIONS + RETRY_COOLDOWN)
                .toList())
        .hasSize(MAX_ACTIVATIONS + RETRY_COOLDOWN);

    final long childActivations =
        RecordingExporter.getRecords().stream()
            .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
            .filter(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATING)
            .map(Record::getValue)
            .map(ProcessInstanceRecordValue.class::cast)
            .filter(v -> v.getBpmnElementType() == BpmnElementType.SERVICE_TASK)
            .count();
    assertThat(childActivations).isEqualTo(MAX_ACTIVATIONS + 1 + RETRY_COOLDOWN);
  }

  /**
   * Children that complete immediately (a manual task) finish while their batch is still activating
   * siblings. Only the batch that ended on an incident child may start the next batch; otherwise
   * two batches would run concurrently and activate more children than the collection holds.
   * Resolving each incident must let the instance complete with every item processed once.
   */
  @Test
  public void shouldCompleteParallelMiOfImmediatelyCompletingChildrenBeyondThreshold() {
    // given
    final int collectionSize = 20;
    final String processId = "parallel-mi-manual-task";
    final List<Integer> items = IntStream.rangeClosed(1, collectionSize).boxed().toList();
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .manualTask(TASK_ID)
                .multiInstance(
                    mi -> mi.parallel().zeebeInputCollection("=items").zeebeInputElement("item"))
                .endEvent()
                .done())
        .deploy();
    final long processInstanceKey =
        engine.processInstance().ofBpmnProcessId(processId).withVariable("items", items).create();

    // when: every incident is resolved (first breach at 5, then every RETRY_COOLDOWN children)
    final int expectedIncidents = 1 + (collectionSize - MAX_ACTIVATIONS - 1) / RETRY_COOLDOWN;
    for (int i = 0; i < expectedIncidents; i++) {
      final Record<IncidentRecordValue> incident =
          RecordingExporter.incidentRecords(IncidentIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .skip(i)
              .getFirst();
      engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    }

    // then: the instance completes with every collection item activated exactly once
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();

    assertThat(
            RecordingExporter.processInstanceRecords()
                .withProcessInstanceKey(processInstanceKey)
                .limitToProcessInstanceCompleted()
                .withIntent(ProcessInstanceIntent.ELEMENT_ACTIVATING)
                .withElementType(BpmnElementType.MANUAL_TASK)
                .count())
        .isEqualTo(collectionSize);

    // at most one loop-detection incident is open at a time: each incident is only created after
    // the previous one was resolved
    final List<Record<IncidentRecordValue>> incidentRecords =
        RecordingExporter.records()
            .betweenProcessInstance(processInstanceKey)
            .incidentRecords()
            .toList();
    long openIncidents = 0;
    long createdIncidents = 0;
    for (final var incidentRecord : incidentRecords) {
      if (incidentRecord.getIntent() == IncidentIntent.CREATED) {
        openIncidents++;
        createdIncidents++;
        assertThat(openIncidents).as("open loop-detection incidents").isEqualTo(1);
      } else if (incidentRecord.getIntent() == IncidentIntent.RESOLVED) {
        openIncidents--;
      }
    }
    assertThat(createdIncidents).isEqualTo(expectedIncidents);
  }

  /**
   * A parallel MI nested in a parallel MI sub-process has one inner body instance per outer item,
   * all sharing the inner element's activation counter. The batches of these bodies interleave, so
   * one body's child activations move the counter that the other bodies' batches see. Each body
   * must still finish its own collection and complete, instead of stalling with no active child.
   */
  @Test
  public void shouldCompleteNestedParallelMultiInstanceBeyondThreshold() {
    // given
    final int outerCollectionSize = 3;
    final int innerCollectionSize = 5;
    final String processId = "nested-parallel-mi";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .subProcess(
                    "outer",
                    sp ->
                        sp.multiInstance(
                                mi ->
                                    mi.parallel()
                                        .zeebeInputCollectionExpression(
                                            "=for i in 1.." + outerCollectionSize + " return i")
                                        .zeebeInputElement("outerItem"))
                            .embeddedSubProcess()
                            .startEvent()
                            .manualTask(TASK_ID)
                            .multiInstance(
                                mi ->
                                    mi.parallel()
                                        .zeebeInputCollectionExpression(
                                            "=for i in 1.." + innerCollectionSize + " return i")
                                        .zeebeInputElement("item"))
                            .endEvent())
                .endEvent()
                .done())
        .deploy();

    // when
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();
    resolveIncidentsUntilProcessCompleted(processInstanceKey);

    // then: every item of every inner body is activated exactly once
    assertThat(countActivations(processInstanceKey, BpmnElementType.MANUAL_TASK))
        .isEqualTo(outerCollectionSize * innerCollectionSize);
  }

  /**
   * Two tokens that reach the same parallel MI concurrently create two body instances that share
   * the element's activation counter. Both bodies must process their whole collection and complete.
   */
  @Test
  public void shouldCompleteConcurrentParallelMultiInstanceBodiesBeyondThreshold() {
    // given
    final int collectionSize = 6;
    final String processId = "concurrent-parallel-mi";
    final var builder =
        Bpmn.createExecutableProcess(processId).startEvent().parallelGateway("fork");
    builder
        .manualTask(TASK_ID)
        .multiInstance(
            mi ->
                mi.parallel()
                    .zeebeInputCollectionExpression("=for i in 1.." + collectionSize + " return i")
                    .zeebeInputElement("item"))
        .endEvent();
    builder.moveToNode("fork").connectTo(TASK_ID);
    engine.deployment().withXmlResource(builder.done()).deploy();

    // when
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();
    resolveIncidentsUntilProcessCompleted(processInstanceKey);

    // then: both bodies activate every item exactly once
    assertThat(countActivations(processInstanceKey, BpmnElementType.MANUAL_TASK))
        .isEqualTo(2L * collectionSize);
  }

  /**
   * The batch is suspended on the child that raised the loop-detection incident. If the broker
   * restarts with a loop-detection configuration under which that child would not have raised an
   * incident, the body must still resume the suspended batch once its children finished, instead of
   * stalling with unactivated collection items.
   */
  @Test
  public void shouldResumeSuspendedBatchAfterRestartWithChangedLoopDetectionConfig() {
    // given: the batch is suspended after the child that crossed the threshold
    final int collectionSize = 10;
    final List<Integer> items = IntStream.rangeClosed(1, collectionSize).boxed().toList();
    engine.deployment().withXmlResource(parallelMiProcess()).deploy();
    final long processInstanceKey =
        engine
            .processInstance()
            .ofBpmnProcessId(PARALLEL_PROCESS_ID)
            .withVariable("items", items)
            .create();
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();

    // when: the broker restarts with a threshold the suspended batch no longer crosses
    engine.stop();
    engine.withEngineConfig(cfg -> cfg.setMaxElementActivationCount(collectionSize * 10));
    engine.start();

    engine.incident().ofInstance(processInstanceKey).withKey(incident.getKey()).resolve();
    completeJobs(processInstanceKey, 0, MAX_ACTIVATIONS + 1);
    completeJobs(processInstanceKey, MAX_ACTIVATIONS + 1, collectionSize - MAX_ACTIVATIONS - 1);

    // then: the remaining items are activated and the process instance completes
    RecordingExporter.processInstanceRecords(ProcessInstanceIntent.ELEMENT_COMPLETED)
        .withProcessInstanceKey(processInstanceKey)
        .withElementType(BpmnElementType.PROCESS)
        .getFirst();
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK))
        .isEqualTo(collectionSize);
  }

  /**
   * A multi-instance activity with an empty input collection creates no children, so the children's
   * activation counter never moves. If the body loops back to itself, the body activations are the
   * only recurring ones and must be bounded on their own.
   */
  @Test
  public void shouldRaiseIncidentWhenEmptyMultiInstanceBodyLoopsBackToItself() {
    // given
    final String processId = "empty-mi-self-loop";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .serviceTask(
                    TASK_ID,
                    t ->
                        t.zeebeJobType(JOB_TYPE)
                            .multiInstance(
                                mi ->
                                    mi.parallel()
                                        .zeebeInputCollectionExpression("=[]")
                                        .zeebeInputElement("item")))
                .connectTo(TASK_ID)
                .done())
        .deploy();

    // when
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // then: the body activation beyond the threshold raises the incident on the body
    final Record<IncidentRecordValue> firstIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(firstIncident.getValue())
        .extracting(IncidentRecordValue::getErrorType, IncidentRecordValue::getElementId)
        .containsExactly(ErrorType.EXECUTION_LIMIT_EXCEEDED, TASK_ID);
    assertThat(countActivations(processInstanceKey, BpmnElementType.MULTI_INSTANCE_BODY))
        .isEqualTo(MAX_ACTIVATIONS + 1);

    // when: the incident is resolved, the loop continues for the retry cooldown only
    engine.incident().ofInstance(processInstanceKey).withKey(firstIncident.getKey()).resolve();

    // then
    final Record<IncidentRecordValue> secondIncident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .skip(1)
            .getFirst();
    assertThat(secondIncident.getValue().getElementId()).isEqualTo(TASK_ID);
    assertThat(countActivations(processInstanceKey, BpmnElementType.MULTI_INSTANCE_BODY))
        .isEqualTo(MAX_ACTIVATIONS + 1 + RETRY_COOLDOWN);
    assertThat(countActivations(processInstanceKey, BpmnElementType.SERVICE_TASK)).isZero();
  }

  @Test
  public void shouldRaiseIncidentOnEmptyMultiInstanceBodyLoopingThroughExclusiveGateway() {
    // given: the gateway is entered first, so it is always one activation ahead of the body
    final String processId = "empty-mi-xor-loop";
    engine
        .deployment()
        .withXmlResource(
            Bpmn.createExecutableProcess(processId)
                .startEvent()
                .exclusiveGateway(GATEWAY_ID)
                .conditionExpression("=false")
                .endEvent()
                .moveToLastExclusiveGateway()
                .defaultFlow()
                .serviceTask(
                    TASK_ID,
                    t ->
                        t.zeebeJobType(JOB_TYPE)
                            .multiInstance(
                                mi ->
                                    mi.parallel()
                                        .zeebeInputCollectionExpression("=[]")
                                        .zeebeInputElement("item")))
                .connectTo(GATEWAY_ID)
                .done())
        .deploy();

    // when
    final long processInstanceKey = engine.processInstance().ofBpmnProcessId(processId).create();

    // then: the gateway defers its breach so the incident names the looping body
    final Record<IncidentRecordValue> incident =
        RecordingExporter.incidentRecords(IncidentIntent.CREATED)
            .withProcessInstanceKey(processInstanceKey)
            .getFirst();
    assertThat(incident.getValue().getElementId()).isEqualTo(TASK_ID);
    assertThat(countActivations(processInstanceKey, BpmnElementType.MULTI_INSTANCE_BODY))
        .isEqualTo(MAX_ACTIVATIONS + 1);
  }

  /**
   * Resolves loop-detection incidents one by one, in creation order, until the process instance
   * completes. Fails if the instance gets stuck, i.e. neither completes nor raises a new incident.
   */
  private void resolveIncidentsUntilProcessCompleted(final long processInstanceKey) {
    int resolved = 0;
    while (true) {
      final int alreadyResolved = resolved;
      Awaitility.await("process instance completes or raises a new incident")
          .until(
              () ->
                  isProcessCompleted(processInstanceKey)
                      || createdIncidentKeys(processInstanceKey).size() > alreadyResolved);
      if (isProcessCompleted(processInstanceKey)) {
        return;
      }
      final long incidentKey = createdIncidentKeys(processInstanceKey).get(resolved);
      engine.incident().ofInstance(processInstanceKey).withKey(incidentKey).resolve();
      resolved++;
    }
  }

  private static boolean isProcessCompleted(final long processInstanceKey) {
    return RecordingExporter.getRecords().stream()
        .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
        .filter(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_COMPLETED)
        .filter(r -> r.getKey() == processInstanceKey)
        .findAny()
        .isPresent();
  }

  private static List<Long> createdIncidentKeys(final long processInstanceKey) {
    return RecordingExporter.getRecords().stream()
        .filter(r -> r.getValueType() == ValueType.INCIDENT)
        .filter(r -> r.getIntent() == IncidentIntent.CREATED)
        .filter(
            r -> ((IncidentRecordValue) r.getValue()).getProcessInstanceKey() == processInstanceKey)
        .map(Record::getKey)
        .toList();
  }

  private static long countActivations(
      final long processInstanceKey, final BpmnElementType elementType) {
    return RecordingExporter.getRecords().stream()
        .filter(r -> r.getValueType() == ValueType.PROCESS_INSTANCE)
        .filter(r -> r.getIntent() == ProcessInstanceIntent.ELEMENT_ACTIVATING)
        .filter(
            r -> {
              final var value = (ProcessInstanceRecordValue) r.getValue();
              return value.getProcessInstanceKey() == processInstanceKey
                  && value.getBpmnElementType() == elementType;
            })
        // an engine restart re-exports the records written before it
        .map(Record::getKey)
        .distinct()
        .count();
  }

  private void completeJobs(final long processInstanceKey, final int offset, final int count) {
    for (int i = offset; i < offset + count; i++) {
      final long jobKey =
          RecordingExporter.jobRecords(JobIntent.CREATED)
              .withProcessInstanceKey(processInstanceKey)
              .withType(JOB_TYPE)
              .map(Record::getKey)
              .distinct()
              .skip(i)
              .findFirst()
              .orElseThrow();
      engine.job().withKey(jobKey).complete();
    }
  }
}
