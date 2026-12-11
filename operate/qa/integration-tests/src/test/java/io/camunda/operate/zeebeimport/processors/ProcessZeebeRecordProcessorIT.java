/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.operate.zeebeimport.processors;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.operate.entities.ProcessDefinitionState;
import io.camunda.operate.entities.ProcessEntity;
import io.camunda.operate.exceptions.PersistenceException;
import io.camunda.operate.schema.indices.ProcessIndex;
import io.camunda.operate.store.BatchRequest;
import io.camunda.operate.util.j5templates.OperateSearchAbstractIT;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.deployment.ImmutableProcess;
import io.camunda.zeebe.protocol.record.value.deployment.Process;
import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.annotation.Autowired;

public class ProcessZeebeRecordProcessorIT extends OperateSearchAbstractIT {

  @Autowired private ProcessIndex processIndex;
  @Autowired private ProcessZeebeRecordProcessor processZeebeRecordProcessor;
  @Autowired private BeanFactory beanFactory;

  private long processDefinitionKey;
  private byte[] bpmnXml;

  @BeforeEach
  void setUp() {
    processDefinitionKey = ThreadLocalRandom.current().nextLong(1, Long.MAX_VALUE);
    bpmnXml =
        testResourceManager.readResourceFileContentsAsString("demoProcess_v_1.bpmn").getBytes();
  }

  @Test
  public void shouldImportCreatedProcessAsActive() throws Exception {
    // when
    importRecords(ProcessIntent.CREATED);

    // then
    final ProcessEntity process = findProcess().orElseThrow();
    assertThat(process.getState()).isEqualTo(ProcessDefinitionState.ACTIVE);
    assertThat(process.getBpmnProcessId()).isEqualTo("demoProcess");
  }

  @Test
  public void shouldImportDrainingState() throws Exception {
    // when
    importRecords(ProcessIntent.CREATED, ProcessIntent.DRAINING);

    // then
    assertThat(findProcess().orElseThrow().getState()).isEqualTo(ProcessDefinitionState.DRAINING);
  }

  @Test
  public void shouldImportFullyDeletedAsDeleted() throws Exception {
    // when
    importRecords(ProcessIntent.CREATED, ProcessIntent.DRAINING, ProcessIntent.FULLY_DELETED);

    // then
    assertThat(findProcess().orElseThrow().getState()).isEqualTo(ProcessDefinitionState.DELETED);
  }

  @Test
  public void shouldNotChangeStateOnPerPartitionDeleted() throws Exception {
    // when
    importRecords(ProcessIntent.CREATED, ProcessIntent.DRAINING, ProcessIntent.DELETED);

    // then
    assertThat(findProcess().orElseThrow().getState()).isEqualTo(ProcessDefinitionState.DRAINING);
  }

  @Test
  public void shouldKeepDrainingWhenCreatedFromAnotherPartitionArrivesLater() throws Exception {
    // given
    importRecords(ProcessIntent.CREATED, ProcessIntent.DRAINING);

    // when
    importRecords(ProcessIntent.CREATED);

    // then
    assertThat(findProcess().orElseThrow().getState()).isEqualTo(ProcessDefinitionState.DRAINING);
  }

  @Test
  public void shouldKeepDeletedWhenDrainingFromAnotherPartitionArrivesLater() throws Exception {
    // given
    importRecords(ProcessIntent.CREATED, ProcessIntent.FULLY_DELETED);

    // when
    importRecords(ProcessIntent.DRAINING);

    // then
    assertThat(findProcess().orElseThrow().getState()).isEqualTo(ProcessDefinitionState.DELETED);
  }

  @Test
  public void shouldIgnoreStateChangeOfMissingProcess() throws Exception {
    // when - the process document was already removed, e.g. by Operate's delete operation
    importRecords(ProcessIntent.DRAINING, ProcessIntent.FULLY_DELETED);

    // then
    assertThat(findProcess()).isEmpty();
  }

  private Optional<ProcessEntity> findProcess() throws IOException {
    final List<ProcessEntity> processes =
        testSearchRepository.searchTerm(
            processIndex.getFullQualifiedName(),
            ProcessIndex.KEY,
            processDefinitionKey,
            ProcessEntity.class,
            10);
    return processes.stream().findFirst();
  }

  private void importRecords(final ProcessIntent... intents) throws PersistenceException {
    final BatchRequest batchRequest = beanFactory.getBean(BatchRequest.class);
    for (final ProcessIntent intent : intents) {
      processZeebeRecordProcessor.processDeploymentRecord(createRecord(intent), batchRequest);
    }
    batchRequest.execute();
    searchContainerManager.refreshIndices(processIndex.getFullQualifiedName());
  }

  private Record<Process> createRecord(final ProcessIntent intent) {
    final Process process =
        ImmutableProcess.builder()
            .withProcessDefinitionKey(processDefinitionKey)
            .withBpmnProcessId("demoProcess")
            .withVersion(1)
            .withVersionTag("")
            .withResourceName("demoProcess_v_1.bpmn")
            .withResource(bpmnXml)
            .withTenantId("<default>")
            .build();
    return ImmutableRecord.<Process>builder()
        .withKey(processDefinitionKey)
        .withPartitionId(1)
        .withIntent(intent)
        .withTimestamp(Instant.now().toEpochMilli())
        .withValueType(ValueType.PROCESS)
        .withValue(process)
        .build();
  }
}
