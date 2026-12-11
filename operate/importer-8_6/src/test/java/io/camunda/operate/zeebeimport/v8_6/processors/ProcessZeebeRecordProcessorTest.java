/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.operate.zeebeimport.v8_6.processors;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.operate.entities.ProcessEntity;
import io.camunda.operate.schema.indices.ProcessIndex;
import io.camunda.operate.store.BatchRequest;
import io.camunda.operate.store.ListViewStore;
import io.camunda.operate.zeebeimport.util.XMLUtil;
import io.camunda.zeebe.protocol.record.ImmutableRecord;
import io.camunda.zeebe.protocol.record.Record;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessIntent;
import io.camunda.zeebe.protocol.record.value.deployment.ImmutableProcess;
import io.camunda.zeebe.protocol.record.value.deployment.Process;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class ProcessZeebeRecordProcessorTest {

  @Mock private ProcessIndex processIndex;
  @Mock private ListViewStore listViewStore;
  @Mock private XMLUtil xmlUtil;
  @InjectMocks private ProcessZeebeRecordProcessor processor;

  // After an upgrade, a lagging partition may still import 8.6 CREATED records for a definition
  // whose state an 8.7 DRAINING or FULLY_DELETED record already set.
  @Test
  void shouldKeepExistingProcessDocumentOnCreated() throws Exception {
    // given
    when(processIndex.getFullQualifiedName()).thenReturn("process-index");
    final BatchRequest batchRequest = mock(BatchRequest.class);
    final Record<Process> record =
        ImmutableRecord.<Process>builder()
            .withIntent(ProcessIntent.CREATED)
            .withValueType(ValueType.PROCESS)
            .withValue(
                ImmutableProcess.builder()
                    .withProcessDefinitionKey(123L)
                    .withBpmnProcessId("process")
                    .withVersionTag("")
                    .withResourceName("process.bpmn")
                    .withResource(new byte[0])
                    .build())
            .build();

    // when
    processor.processDeploymentRecord(record, batchRequest);

    // then
    verify(batchRequest)
        .upsertWithScript(
            eq("process-index"),
            eq("123"),
            any(ProcessEntity.class),
            eq("ctx.op = 'none';"),
            eq(Map.of()));
    verify(batchRequest, never()).addWithId(anyString(), anyString(), any());
  }
}
