/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.scaling;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.zeebe.engine.state.immutable.RoutingState;
import io.camunda.zeebe.engine.util.EngineRule;
import io.camunda.zeebe.engine.util.RecordToWrite;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.builder.StartEventBuilder;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.intent.ConditionalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.MessageStartEventSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.intent.SignalSubscriptionIntent;
import io.camunda.zeebe.protocol.record.intent.scaling.ScaleIntent;
import io.camunda.zeebe.protocol.record.value.deployment.Process;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.test.util.record.RecordStream;
import io.camunda.zeebe.test.util.record.RecordingExporter;
import io.camunda.zeebe.test.util.record.RecordingExporterTestWatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TestWatcher;

/**
 * A partition that is added by a scale up inherits the process definitions, but no start event
 * subscriptions. When it is marked as bootstrapped it subscribes the start events of the latest
 * version that is neither suspended nor draining, which is not always the highest version.
 *
 * <p>The new partition is simulated by an engine that already runs three partitions while the
 * routing state only knows two of them. The third partition doesn't receive the deployments and
 * suspensions; the definitions are copied to it by writing the events, which is what a replay does.
 */
public class ScaleUpStartEventSubscriptionTest {

  private static final int NEW_PARTITION = 3;

  @Rule
  public final EngineRule engine =
      EngineRule.multiplePartition(NEW_PARTITION)
          .withInitialRoutingState(
              new InMemoryRoutingState(
                  Map.of(1, 0L, 2, 0L),
                  Set.of(1, 2, NEW_PARTITION),
                  new RoutingState.MessageCorrelation.HashMod(2)));

  @Rule public final TestWatcher recordingExporterTestWatcher = new RecordingExporterTestWatcher();

  @Before
  public void keepNewPartitionEmpty() {
    engine.interceptInterPartitionCommands(
        (receiver, valueType, intent, key, command) -> receiver != NEW_PARTITION);
  }

  @Test
  public void shouldSubscribeMessageStartEventOfOwnerWhenLatestVersionIsSuspended() {
    // given - v1 is the owner because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deploy(processId, "v2", s -> s.message(processId + "-msg"));
    suspend(v2Key);
    inheritOnNewPartition(v1Key, v2Key);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - the suspended version doesn't get a subscription
    assertThat(
            bootstrapRecordsOfNewPartition()
                .messageStartEventSubscriptionRecords()
                .onlyEvents()
                .toList())
        .extracting(r -> r.getValue().getProcessDefinitionKey(), Record::getIntent)
        .containsExactly(tuple(v1Key, MessageStartEventSubscriptionIntent.CREATED));
  }

  @Test
  public void shouldSubscribeSignalStartEventOfOwnerWhenLatestVersionIsSuspended() {
    // given - v1 is the owner because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.signal(processId + "-sig"));
    final long v2Key = deploy(processId, "v2", s -> s.signal(processId + "-sig"));
    suspend(v2Key);
    inheritOnNewPartition(v1Key, v2Key);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - the suspended version doesn't get a subscription
    assertThat(bootstrapRecordsOfNewPartition().signalSubscriptionRecords().onlyEvents().toList())
        .extracting(r -> r.getValue().getProcessDefinitionKey(), Record::getIntent)
        .containsExactly(tuple(v1Key, SignalSubscriptionIntent.CREATED));
  }

  @Test
  public void shouldSubscribeConditionalStartEventOfOwnerWhenLatestVersionIsSuspended() {
    // given - v1 is the owner because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.condition(c -> c.condition("=x > 0")));
    final long v2Key = deploy(processId, "v2", s -> s.condition(c -> c.condition("=x > 0")));
    suspend(v2Key);
    inheritOnNewPartition(v1Key, v2Key);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - the suspended version doesn't get a subscription
    assertThat(
            bootstrapRecordsOfNewPartition().conditionalSubscriptionRecords().onlyEvents().toList())
        .extracting(r -> r.getValue().getProcessDefinitionKey(), Record::getIntent)
        .containsExactly(tuple(v1Key, ConditionalSubscriptionIntent.CREATED));
  }

  @Test
  public void shouldNotCreateTimerOnNewPartition() {
    // given - v1 is the owner because v2 is suspended
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long v2Key = deploy(processId, "v2", s -> s.timerWithCycle("R/PT1M"));
    suspend(v2Key);
    inheritOnNewPartition(v1Key, v2Key);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - timer start events only exist on the deployment partition
    assertThat(bootstrapRecordsOfNewPartition().timerRecords().toList()).isEmpty();
  }

  @Test
  public void shouldSubscribeMessageStartEventOfLatestVersionWhenNothingIsSuspended() {
    // given - both versions are active, so the highest one is the owner
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deploy(processId, "v2", s -> s.message(processId + "-msg"));
    inheritOnNewPartition(v1Key, v2Key, null);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then
    assertThat(
            bootstrapRecordsOfNewPartition()
                .messageStartEventSubscriptionRecords()
                .onlyEvents()
                .toList())
        .extracting(r -> r.getValue().getProcessDefinitionKey(), Record::getIntent)
        .containsExactly(tuple(v2Key, MessageStartEventSubscriptionIntent.CREATED));
  }

  @Test
  public void shouldNotCreateTimerOnNewPartitionWhenNothingIsSuspended() {
    // given - both versions are active, so the highest one is the owner
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.timerWithCycle("R/PT1M"));
    final long v2Key = deploy(processId, "v2", s -> s.timerWithCycle("R/PT1M"));
    inheritOnNewPartition(v1Key, v2Key, null);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - timer start events only exist on the deployment partition
    assertThat(bootstrapRecordsOfNewPartition().timerRecords().toList()).isEmpty();
  }

  @Test
  public void shouldSubscribeMessageStartEventOfOwnerWhenLatestVersionIsDraining() {
    // given - v1 is the owner because v2 is draining
    final var processId = Strings.newRandomValidBpmnId();
    final long v1Key = deploy(processId, "v1", s -> s.message(processId + "-msg"));
    final long v2Key = deploy(processId, "v2", s -> s.message(processId + "-msg"));
    inheritOnNewPartition(v1Key, v2Key, ProcessIntent.DRAINING);

    // when
    engine.scale().markPartitionBootstrapped().markBootstrapped(NEW_PARTITION);

    // then - the draining version doesn't get a subscription
    assertThat(
            bootstrapRecordsOfNewPartition()
                .messageStartEventSubscriptionRecords()
                .onlyEvents()
                .toList())
        .extracting(r -> r.getValue().getProcessDefinitionKey(), Record::getIntent)
        .containsExactly(tuple(v1Key, MessageStartEventSubscriptionIntent.CREATED));
  }

  private long deploy(
      final String processId, final String taskId, final UnaryOperator<StartEventBuilder> start) {
    final var process =
        start
            .apply(Bpmn.createExecutableProcess(processId).startEvent())
            .task(taskId)
            .endEvent()
            .done();
    return engine
        .deployment()
        .withXmlResource(process)
        // the new partition never acknowledges the distribution, so wait for partition 1 only
        .expectCreated()
        .deploy()
        .getValue()
        .getProcessesMetadata()
        .getFirst()
        .getProcessDefinitionKey();
  }

  private void suspend(final long processDefinitionKey) {
    engine.processDefinitionSuspension().withProcessDefinitionKey(processDefinitionKey).suspend();
  }

  private void inheritOnNewPartition(final long v1Key, final long v2Key) {
    inheritOnNewPartition(v1Key, v2Key, ProcessIntent.SUSPENDED);
  }

  /**
   * Gives the new partition the two versions without any subscription: the events are replayed on
   * it after a restart. {@code v2State} is the event that follows the creation of the second
   * version ({@link ProcessIntent#SUSPENDED} or {@link ProcessIntent#DRAINING}), or {@code null} to
   * leave it active. The restart also removes the interception of the inter-partition commands, so
   * that the new partition receives the bootstrap command.
   */
  private void inheritOnNewPartition(
      final long v1Key, final long v2Key, final ProcessIntent v2State) {
    final var v1 = createdProcess(v1Key);
    final var v2 = createdProcess(v2Key);
    final var events = new ArrayList<RecordToWrite>();
    events.add(RecordToWrite.event().key(v1Key).process(ProcessIntent.CREATED, copyOf(v1)));
    events.add(RecordToWrite.event().key(v2Key).process(ProcessIntent.CREATED, copyOf(v2)));
    if (v2State != null) {
      final var v2Record = copyOf(v2);
      if (v2State == ProcessIntent.DRAINING) {
        // still being drained on the partitions that already run
        v2Record.setDrainPartitions(List.of(1, 2));
      }
      events.add(RecordToWrite.event().key(v2Key).process(v2State, v2Record));
    }
    engine.stop();
    engine.writeRecordsOnPartition(NEW_PARTITION, events.toArray(RecordToWrite[]::new));
    engine.start();
  }

  private static Process createdProcess(final long processDefinitionKey) {
    return RecordingExporter.processRecords(ProcessIntent.CREATED)
        .withPartitionId(1)
        .withProcessDefinitionKey(processDefinitionKey)
        .getFirst()
        .getValue();
  }

  private static ProcessRecord copyOf(final Process process) {
    return new ProcessRecord()
        .setKey(process.getProcessDefinitionKey())
        .setBpmnProcessId(process.getBpmnProcessId())
        .setVersion(process.getVersion())
        .setResourceName(process.getResourceName())
        .setResource(new UnsafeBuffer(process.getResource()))
        .setChecksum(new UnsafeBuffer(process.getChecksum()))
        .setDeploymentKey(process.getDeploymentKey())
        .setTenantId(process.getTenantId());
  }

  /** What the new partition wrote while it processed the bootstrap command. */
  private static RecordStream bootstrapRecordsOfNewPartition() {
    return RecordingExporter.records()
        .withPartitionId(NEW_PARTITION)
        .skipUntil(r -> r.getIntent() == ScaleIntent.PARTITION_BOOTSTRAPPED)
        .limit(r -> r.getIntent() == ScaleIntent.SCALED_UP);
  }
}
