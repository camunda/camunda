/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.deployment;

import static io.camunda.zeebe.util.buffer.BufferUtil.wrapString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.db.ColumnFamily;
import io.camunda.zeebe.db.TransactionContext;
import io.camunda.zeebe.db.ZeebeDb;
import io.camunda.zeebe.db.ZeebeDbInconsistentException;
import io.camunda.zeebe.db.impl.DbCompositeKey;
import io.camunda.zeebe.db.impl.DbLong;
import io.camunda.zeebe.db.impl.DbString;
import io.camunda.zeebe.db.impl.DbTenantAwareKey;
import io.camunda.zeebe.db.impl.DbTenantAwareKey.PlacementType;
import io.camunda.zeebe.el.ExpressionLanguageMetrics;
import io.camunda.zeebe.engine.processing.deployment.model.BpmnFactory;
import io.camunda.zeebe.engine.processing.deployment.model.element.AbstractFlowElement;
import io.camunda.zeebe.engine.processing.deployment.model.element.ExecutableProcess;
import io.camunda.zeebe.engine.state.deployment.PersistedProcess.PersistedProcessState;
import io.camunda.zeebe.engine.state.immutable.ProcessState.PersistedProcessVisitor;
import io.camunda.zeebe.engine.state.immutable.ProcessState.ProcessIdentifier;
import io.camunda.zeebe.engine.state.mutable.MutableProcessState;
import io.camunda.zeebe.engine.state.mutable.MutableProcessingState;
import io.camunda.zeebe.engine.util.ProcessingStateExtension;
import io.camunda.zeebe.model.bpmn.Bpmn;
import io.camunda.zeebe.model.bpmn.BpmnModelInstance;
import io.camunda.zeebe.protocol.Protocol;
import io.camunda.zeebe.protocol.ZbColumnFamilies;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DeploymentRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.stream.api.state.KeyGenerator;
import io.camunda.zeebe.test.util.Strings;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.time.InstantSource;
import java.util.List;
import java.util.function.LongConsumer;
import org.agrona.io.DirectBufferInputStream;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

@ExtendWith(ProcessingStateExtension.class)
public final class ProcessStateTest {

  private static final Long FIRST_PROCESS_KEY =
      Protocol.encodePartitionId(Protocol.DEPLOYMENT_PARTITION, 1);
  private static final String TENANT_ID = "defaultTenant";
  private MutableProcessState processState;
  private MutableProcessingState processingState;
  private ZeebeDb<ZbColumnFamilies> zeebeDb;
  private TransactionContext transactionContext;

  @BeforeEach
  public void setUp() {
    processState = processingState.getProcessState();
  }

  @Test
  public void shouldGetInitialProcessVersion() {
    // given

    // when
    final long nextProcessVersion = processState.getLatestProcessVersion("foo", TENANT_ID);

    // then
    assertThat(nextProcessVersion).isZero();
  }

  @Test
  public void shouldGetProcessVersion() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    final long processVersion = processState.getLatestProcessVersion("processId", TENANT_ID);

    // then
    assertThat(processVersion).isEqualTo(1L);
  }

  @Test
  public void shouldIncrementProcessVersion() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    final var processRecord2 = creatingProcessRecord(processingState);
    processState.putProcess(processRecord2.getKey(), processRecord2);

    // when
    processState.putProcess(processRecord2.getKey(), processRecord2);

    // then
    final long processVersion = processState.getLatestProcessVersion("processId", TENANT_ID);
    assertThat(processVersion).isEqualTo(2L);
  }

  @Test
  public void shouldNotIncrementProcessVersionForDifferentProcessId() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    final var processRecord2 = creatingProcessRecord(processingState, "other");

    // when
    processState.putProcess(processRecord2.getKey(), processRecord2);

    // then
    final long processVersion = processState.getLatestProcessVersion("processId", TENANT_ID);
    assertThat(processVersion).isEqualTo(1L);
    final long otherversion = processState.getLatestProcessVersion("other", TENANT_ID);
    assertThat(otherversion).isEqualTo(1L);
  }

  @Test
  public void shouldGetInitialNextProcessVersion() {
    // given

    // when
    final long nextProcessVersion = processState.getNextProcessVersion("foo", TENANT_ID);

    // then
    assertThat(nextProcessVersion).isEqualTo(1L);
  }

  @Test
  public void shouldGetNextProcessVersion() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    final long processVersion = processState.getNextProcessVersion("processId", TENANT_ID);

    // then
    assertThat(processVersion).isEqualTo(2L);
  }

  @Test
  public void shouldIncrementNextProcessVersion() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    final var processRecord2 = creatingProcessRecord(processingState);

    // when
    processState.putProcess(processRecord2.getKey(), processRecord2);

    // then
    final long processVersion = processState.getNextProcessVersion("processId", TENANT_ID);
    assertThat(processVersion).isEqualTo(3L);
  }

  @Test
  public void shouldNotIncrementOnNextProcessVersionOnDuplicate() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    processState.putProcess(processRecord.getKey(), processRecord);

    // then
    final long processVersion = processState.getNextProcessVersion("processId", TENANT_ID);
    assertThat(processVersion).isEqualTo(2L);
  }

  @Test
  public void shouldFindPreviousProcessVersion() {
    // given
    final var versionOneRecord = creatingProcessRecord(processingState).setVersion(1);
    final var versionTwoRecord = creatingProcessRecord(processingState).setVersion(2);
    processState.putProcess(versionOneRecord.getKey(), versionOneRecord);
    processState.putProcess(versionTwoRecord.getKey(), versionTwoRecord);

    // when
    final var processVersion = processState.findProcessVersionBefore("processId", 2, TENANT_ID);

    // then
    assertThat(processVersion).isNotEmpty();
    assertThat(processVersion.get()).isEqualTo(1);
  }

  @Test
  public void shouldReturnEmptyOptionalWhenFindingVersionWithoutPrevious() {
    // given
    final var versionOneRecord = creatingProcessRecord(processingState).setVersion(1);
    processState.putProcess(versionOneRecord.getKey(), versionOneRecord);

    // when
    final var processVersion = processState.findProcessVersionBefore("processId", 1, TENANT_ID);

    // then
    assertThat(processVersion).isEmpty();
  }

  @Test
  public void shouldReturnEmptyOptionalWhenGivenVersionIsNotKnown() {
    // given
    final var versionOneRecord = creatingProcessRecord(processingState).setVersion(1);
    processState.putProcess(versionOneRecord.getKey(), versionOneRecord);

    // when
    final var processVersion = processState.findProcessVersionBefore("processId", 2, TENANT_ID);

    // then
    assertThat(processVersion).isEmpty();
  }

  @Test
  public void shouldReturnEmptyListForUnknownProcessIdOnGetKnownProcessVersions() {
    // given / when
    final var versions = processState.getKnownProcessVersions("unknownProcess", TENANT_ID);

    // then
    assertThat(versions).isEmpty();
  }

  @Test
  public void shouldReturnAllVersionsOnGetKnownProcessVersions() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    final var v3 = creatingProcessRecord(processingState, "processId", 3);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.putProcess(v3.getKey(), v3);

    // when
    final var versions = processState.getKnownProcessVersions("processId", TENANT_ID);

    // then
    assertThat(versions).containsExactlyInAnyOrder(1L, 2L, 3L);
  }

  @Test
  public void shouldNotReturnVersionsForDifferentProcessIdOnGetKnownProcessVersions() {
    // given
    final var processRecord = creatingProcessRecord(processingState, "processId", 1);
    final var otherRecord = creatingProcessRecord(processingState, "otherProcess", 1);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.putProcess(otherRecord.getKey(), otherRecord);

    // when
    final var versions = processState.getKnownProcessVersions("processId", TENANT_ID);

    // then
    assertThat(versions).containsExactly(1L);
  }

  @Test
  public void shouldNotReturnDeletedVersionOnGetKnownProcessVersions() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);

    // when
    processState.deleteProcess(v1);
    final var versions = processState.getKnownProcessVersions("processId", TENANT_ID);

    // then
    assertThat(versions).containsExactly(2L);
  }

  @Test
  public void shouldNotIncrementNextProcessVersionForDifferentProcessId() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    final var processRecord2 = creatingProcessRecord(processingState, "other");

    // when
    processState.putProcess(processRecord2.getKey(), processRecord2);

    // then
    final long processVersion = processState.getNextProcessVersion("processId", TENANT_ID);
    assertThat(processVersion).isEqualTo(2L);
    final long otherversion = processState.getNextProcessVersion("other", TENANT_ID);
    assertThat(otherversion).isEqualTo(2L);
  }

  @Test
  // Regression test for https://github.com/camunda/camunda/issues/14309#issuecomment-1731052065
  public void shouldStoreVersionsInCacheSeparately() {
    // given
    final var process1V1 = creatingProcessRecord(processingState, "process1").setVersion(1);
    final var process2V1 = creatingProcessRecord(processingState, "process2").setVersion(1);
    final var process2V2 = creatingProcessRecord(processingState, "process2").setVersion(2);
    processState.putProcess(process1V1.getKey(), process1V1);
    processState.putProcess(process2V1.getKey(), process2V1);
    processState.putProcess(process2V2.getKey(), process2V2);

    // when
    // After clearing the cache we must get the object from the state to ensure that they are
    // available in the cache.
    processState.clearCache();
    processState.getNextProcessVersion("process1", TENANT_ID);
    processState.getNextProcessVersion("process2", TENANT_ID);

    // then
    // The processes in the cache should not reference the same object.
    assertThat(processState.getNextProcessVersion("process1", TENANT_ID)).isEqualTo(2);
  }

  @Test
  public void shouldReturnNullOnGetLatest() {
    // given

    // when
    final DeployedProcess deployedProcess =
        processState.getLatestProcessVersionByProcessId(wrapString("deployedProcess"), TENANT_ID);

    // then
    Assertions.assertThat(deployedProcess).isNull();
  }

  @Test
  public void shouldReturnNullOnGetProcessByKey() {
    // given

    // when
    final DeployedProcess deployedProcess = processState.getProcessByKeyAndTenant(0, TENANT_ID);

    // then
    Assertions.assertThat(deployedProcess).isNull();
  }

  @Test
  public void shouldReturnNullOnGetProcessByProcessIdAndVersion() {
    // given

    // when
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("foo"), 0, TENANT_ID);

    // then
    Assertions.assertThat(deployedProcess).isNull();
  }

  @Test
  public void shouldReturnNullOnGetProcessByProcessIdAndDeploymentKey() {
    // given

    // when
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndDeploymentKey(wrapString("foo"), 0, TENANT_ID);

    // then
    Assertions.assertThat(deployedProcess).isNull();
  }

  @Test
  public void shouldReturnNullOnGetProcessByProcessIdAndVersionTag() {
    // given

    // when
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersionTag(wrapString("foo"), "v1.0", TENANT_ID);

    // then
    Assertions.assertThat(deployedProcess).isNull();
  }

  @Test
  public void shouldPutDeploymentToState() {
    // given
    final DeploymentRecord deploymentRecord = creatingDeploymentRecord(processingState);

    // when
    processState.putDeployment(deploymentRecord);

    // then
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    Assertions.assertThat(deployedProcess).isNotNull();
  }

  @Test
  public void shouldPutProcessToState() {
    // given
    final var processRecord = creatingProcessRecord(processingState);

    // when
    processState.putProcess(processRecord.getKey(), processRecord);

    // then
    final var deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    assertThat(deployedProcess).isNotNull();
    assertThat(deployedProcess.getBpmnProcessId()).isEqualTo(wrapString("processId"));
    assertThat(deployedProcess.getVersion()).isEqualTo(1);
    assertThat(deployedProcess.getKey()).isEqualTo(processRecord.getKey());
    assertThat(deployedProcess.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(deployedProcess.getResourceName()).isEqualTo(processRecord.getResourceNameBuffer());
    assertThat(deployedProcess.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());

    final var processByKey =
        processState.getProcessByKeyAndTenant(processRecord.getKey(), processRecord.getTenantId());
    assertThat(processByKey).isNotNull();
    assertThat(processByKey.getBpmnProcessId()).isEqualTo(wrapString("processId"));
    assertThat(processByKey.getVersion()).isEqualTo(1);
    assertThat(processByKey.getKey()).isEqualTo(processRecord.getKey());
    assertThat(processByKey.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(processByKey.getResourceName()).isEqualTo(processRecord.getResourceNameBuffer());
    assertThat(processByKey.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());
  }

  @Test
  public void shouldStoreProcessDefinitionKeyByProcessIdAndDeploymentKey() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(processRecord);

    // then
    final var deployedProcess =
        processState.getProcessByProcessIdAndDeploymentKey(
            wrapString("processId"), processRecord.getDeploymentKey(), TENANT_ID);
    assertThat(deployedProcess).isNotNull();
    assertThat(deployedProcess.getBpmnProcessId()).isEqualTo(wrapString("processId"));
    assertThat(deployedProcess.getVersion()).isEqualTo(1);
    assertThat(deployedProcess.getKey()).isEqualTo(processRecord.getKey());
    assertThat(deployedProcess.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(deployedProcess.getResourceName()).isEqualTo(processRecord.getResourceNameBuffer());
    assertThat(deployedProcess.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());
  }

  @Test
  public void shouldStoreProcessDefinitionKeyByProcessIdAndVersionTag() {
    // given
    final var processId = "processId";
    final var versionTag = "v1.0";
    final var processRecord = creatingProcessRecord(processingState, processId, 1, versionTag);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(processRecord);

    // then
    final var deployedProcess =
        processState.getProcessByProcessIdAndVersionTag(
            wrapString(processId), versionTag, TENANT_ID);
    assertThat(deployedProcess).isNotNull();
    assertThat(deployedProcess.getBpmnProcessId()).isEqualTo(wrapString(processId));
    assertThat(deployedProcess.getVersion()).isEqualTo(1);
    assertThat(deployedProcess.getKey()).isEqualTo(processRecord.getKey());
    assertThat(deployedProcess.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(deployedProcess.getResourceName()).isEqualTo(processRecord.getResourceNameBuffer());
    assertThat(deployedProcess.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());
    assertThat(deployedProcess.getVersionTag()).isEqualTo(versionTag);
  }

  @Test
  public void shouldNotStoreProcessDefinitionKeyByProcessIdAndVersionTagIfVersionTagIsEmpty() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    assertThat(processRecord.getVersionTag()).isEmpty();

    // when
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(processRecord);

    // then
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                wrapString("processId"), processRecord.getVersionTag(), TENANT_ID))
        .isNull();
  }

  @Test
  public void shouldUpdateLatestDigestOnPutProcessToState() {
    // given
    final var processRecord = creatingProcessRecord(processingState);

    // when
    processState.putProcess(processRecord.getKey(), processRecord);

    // then
    final var checksum = processState.getLatestVersionDigest(wrapString("processId"), TENANT_ID);
    assertThat(checksum).isEqualTo(processRecord.getChecksumBuffer());
  }

  @Test
  public void shouldUpdateLatestProcessOnPutProcessToState() {
    // given
    final var processRecord = creatingProcessRecord(processingState);

    // when
    processState.putProcess(processRecord.getKey(), processRecord);

    // then
    final DeployedProcess deployedProcess =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    assertThat(deployedProcess).isNotNull();
    assertThat(deployedProcess.getBpmnProcessId()).isEqualTo(wrapString("processId"));
    assertThat(deployedProcess.getVersion()).isEqualTo(1);
    assertThat(deployedProcess.getKey()).isEqualTo(processRecord.getKey());
    assertThat(deployedProcess.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(deployedProcess.getResourceName()).isEqualTo(processRecord.getResourceNameBuffer());
    assertThat(deployedProcess.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());
  }

  @Test
  public void shouldNotOverwritePreviousRecord() {
    // given
    final DeploymentRecord deploymentRecord = creatingDeploymentRecord(processingState);

    // when
    processState.putDeployment(deploymentRecord);
    deploymentRecord.processesMetadata().iterator().next().setKey(212).setBpmnProcessId("other");

    // then
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    Assertions.assertThat(deployedProcess.getKey())
        .isNotEqualTo(deploymentRecord.processesMetadata().iterator().next().getKey());
    assertThat(deploymentRecord.processesMetadata().iterator().next().getBpmnProcessIdBuffer())
        .isEqualTo(BufferUtil.wrapString("other"));
    Assertions.assertThat(deployedProcess.getBpmnProcessId())
        .isEqualTo(BufferUtil.wrapString("processId"));
  }

  @Test
  public void shouldStoreDifferentProcessVersionsOnPutDeployments() {
    // given

    // when
    processState.putDeployment(creatingDeploymentRecord(processingState));
    processState.putDeployment(creatingDeploymentRecord(processingState));

    // then
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    final DeployedProcess secondProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 2, TENANT_ID);

    Assertions.assertThat(deployedProcess).isNotNull();
    Assertions.assertThat(secondProcess).isNotNull();

    Assertions.assertThat(deployedProcess.getBpmnProcessId())
        .isEqualTo(secondProcess.getBpmnProcessId());
    Assertions.assertThat(deployedProcess.getResourceName())
        .isEqualTo(secondProcess.getResourceName());
    Assertions.assertThat(deployedProcess.getKey()).isNotEqualTo(secondProcess.getKey());

    Assertions.assertThat(deployedProcess.getVersion()).isEqualTo(1);
    Assertions.assertThat(secondProcess.getVersion()).isEqualTo(2);
  }

  @Test
  public void shouldRestartVersionCountOnDifferentProcessId() {
    // given
    processState.putDeployment(creatingDeploymentRecord(processingState));

    // when
    processState.putDeployment(creatingDeploymentRecord(processingState, "otherId"));

    // then
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    final DeployedProcess secondProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("otherId"), 1, TENANT_ID);

    Assertions.assertThat(deployedProcess).isNotNull();
    Assertions.assertThat(secondProcess).isNotNull();

    // getKey's should increase
    Assertions.assertThat(deployedProcess.getKey()).isEqualTo(FIRST_PROCESS_KEY);
    Assertions.assertThat(secondProcess.getKey()).isEqualTo(FIRST_PROCESS_KEY + 1);

    // but versions should restart
    Assertions.assertThat(deployedProcess.getVersion()).isEqualTo(1);
    Assertions.assertThat(secondProcess.getVersion()).isEqualTo(1);
  }

  @Test
  public void shouldGetLatestDeployedProcess() {
    // given
    processState.putDeployment(creatingDeploymentRecord(processingState));
    processState.putDeployment(creatingDeploymentRecord(processingState));

    // when
    final DeployedProcess latestProcess =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    final DeployedProcess firstProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    final DeployedProcess secondProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 2, TENANT_ID);

    Assertions.assertThat(latestProcess).isNotNull();
    Assertions.assertThat(firstProcess).isNotNull();
    Assertions.assertThat(secondProcess).isNotNull();

    Assertions.assertThat(latestProcess.getBpmnProcessId())
        .isEqualTo(secondProcess.getBpmnProcessId());

    Assertions.assertThat(firstProcess.getKey()).isNotEqualTo(latestProcess.getKey());
    Assertions.assertThat(latestProcess.getKey()).isEqualTo(secondProcess.getKey());

    Assertions.assertThat(latestProcess.getResourceName())
        .isEqualTo(secondProcess.getResourceName());
    Assertions.assertThat(latestProcess.getResource()).isEqualTo(secondProcess.getResource());

    Assertions.assertThat(firstProcess.getVersion()).isEqualTo(1);
    Assertions.assertThat(latestProcess.getVersion()).isEqualTo(2);
    Assertions.assertThat(secondProcess.getVersion()).isEqualTo(2);
  }

  @Test
  public void shouldGetLatestDeployedProcessAfterDeploymentWasAdded() {
    // given
    processState.putDeployment(creatingDeploymentRecord(processingState));
    final DeployedProcess firstLatest =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // when
    processState.putDeployment(creatingDeploymentRecord(processingState));

    // then
    final DeployedProcess latestProcess =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    Assertions.assertThat(firstLatest).isNotNull();
    Assertions.assertThat(latestProcess).isNotNull();

    Assertions.assertThat(firstLatest.getBpmnProcessId())
        .isEqualTo(latestProcess.getBpmnProcessId());

    Assertions.assertThat(latestProcess.getKey()).isNotEqualTo(firstLatest.getKey());

    Assertions.assertThat(firstLatest.getResourceName()).isEqualTo(latestProcess.getResourceName());

    Assertions.assertThat(latestProcess.getVersion()).isEqualTo(2);
    Assertions.assertThat(firstLatest.getVersion()).isEqualTo(1);
  }

  @Test
  public void shouldGetExecutableProcess() {
    // given
    final DeploymentRecord deploymentRecord = creatingDeploymentRecord(processingState);
    processState.putDeployment(deploymentRecord);

    // when
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    // then
    final ExecutableProcess process = deployedProcess.getProcess();
    Assertions.assertThat(process).isNotNull();
    final AbstractFlowElement serviceTask = process.getElementById(wrapString("test"));
    Assertions.assertThat(serviceTask).isNotNull();
  }

  @Test
  public void shouldGetExecutableProcessByKey() {
    // given
    final DeploymentRecord deploymentRecord = creatingDeploymentRecord(processingState);
    processState.putDeployment(deploymentRecord);

    // when
    final long processDefinitionKey = FIRST_PROCESS_KEY;
    final DeployedProcess deployedProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, deploymentRecord.getTenantId());

    // then
    final ExecutableProcess process = deployedProcess.getProcess();
    Assertions.assertThat(process).isNotNull();
    final AbstractFlowElement serviceTask = process.getElementById(wrapString("test"));
    Assertions.assertThat(serviceTask).isNotNull();
  }

  @Test
  public void shouldGetExecutableProcessByLatestProcess() {
    // given
    final DeploymentRecord deploymentRecord = creatingDeploymentRecord(processingState);
    processState.putDeployment(deploymentRecord);

    // when
    final DeployedProcess deployedProcess =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    final ExecutableProcess process = deployedProcess.getProcess();
    Assertions.assertThat(process).isNotNull();
    final AbstractFlowElement serviceTask = process.getElementById(wrapString("test"));
    Assertions.assertThat(serviceTask).isNotNull();
  }

  @Test
  public void shouldReturnCachedExecutableProcess() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    final var executableProcess = transform(processRecord);

    // when
    processState.cacheProcess(processRecord.getKey(), TENANT_ID, executableProcess);

    // then
    final var processByKey =
        processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID);
    assertThat(processByKey.getProcess()).isSameAs(executableProcess);
    assertThat(processByKey.getKey()).isEqualTo(processRecord.getKey());
    assertThat(processByKey.getVersion()).isEqualTo(processRecord.getVersion());
    assertThat(processByKey.getResource()).isEqualTo(processRecord.getResourceBuffer());
    assertThat(
            processState
                .getProcessByProcessIdAndVersion(
                    processRecord.getBpmnProcessIdBuffer(), processRecord.getVersion(), TENANT_ID)
                .getProcess())
        .isSameAs(executableProcess);
  }

  @Test
  public void shouldRebuildCachedExecutableProcessAfterCacheIsCleared() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    final var executableProcess = transform(processRecord);
    processState.cacheProcess(processRecord.getKey(), TENANT_ID, executableProcess);

    // when
    processState.clearCache();

    // then
    final var process =
        processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getProcess();
    assertThat(process).isNotSameAs(executableProcess);
    assertThat(process.getElementById(wrapString("test"))).isNotNull();
  }

  @Test
  public void shouldRejectCachingProcessThatIsNotPersisted() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    final var executableProcess = transform(processRecord);

    // when - then
    assertThatThrownBy(
            () -> processState.cacheProcess(processRecord.getKey(), TENANT_ID, executableProcess))
        .isInstanceOf(IllegalStateException.class);
    assertThat(processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID)).isNull();
  }

  @Test
  public void shouldRejectCachingProcessWithDifferentBpmnProcessId() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    final var otherExecutableProcess = transform(creatingProcessRecord(processingState, "other"));

    // when - then
    assertThatThrownBy(
            () ->
                processState.cacheProcess(
                    processRecord.getKey(), TENANT_ID, otherExecutableProcess))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("bpmnProcessId 'processId'")
        .hasMessageContaining("has bpmnProcessId 'other'");
    assertThat(
            processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getProcess())
        .isNotSameAs(otherExecutableProcess);
  }

  @Test
  public void shouldGetProcessByProcessIdAndDeploymentKey() {
    // given
    final var process1Version1 =
        creatingProcessRecord(processingState, "process-1", 1).setDeploymentKey(1L);
    final var process2Version1 =
        creatingProcessRecord(processingState, "process-2", 1).setDeploymentKey(1L);
    final var process1Version2 =
        creatingProcessRecord(processingState, "process-1", 2).setDeploymentKey(2L);
    processState.putProcess(process1Version1.getKey(), process1Version1);
    processState.putProcess(process2Version1.getKey(), process2Version1);
    processState.putProcess(process1Version2.getKey(), process1Version2);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(process1Version1);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(process2Version1);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(process1Version2);

    // when
    final var deployedProcess1 =
        processState.getProcessByProcessIdAndDeploymentKey(wrapString("process-1"), 1L, TENANT_ID);
    final var deployedProcess2 =
        processState.getProcessByProcessIdAndDeploymentKey(wrapString("process-2"), 1L, TENANT_ID);
    final var deployedProcess3 =
        processState.getProcessByProcessIdAndDeploymentKey(wrapString("process-1"), 2L, TENANT_ID);
    final var deployedProcess4 =
        processState.getProcessByProcessIdAndDeploymentKey(wrapString("process-2"), 2L, TENANT_ID);

    // then
    assertThat(deployedProcess1)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process1Version1.getKey());
    assertThat(deployedProcess2)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process2Version1.getKey());
    assertThat(deployedProcess3)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process1Version2.getKey());
    assertThat(deployedProcess4).isNull();
  }

  @Test
  public void shouldGetProcessByProcessIdAndVersionTag() {
    // given
    final var processId1 = "process-1";
    final var processId2 = "process-2";
    final var versionTagV1 = "v1.0";
    final var versionTagV2 = "v2.0";
    final var process1Version1 =
        creatingProcessRecord(processingState, processId1, 1, versionTagV1);
    final var process1Version2 =
        creatingProcessRecord(processingState, processId1, 2, versionTagV2);
    final var process2Version1 =
        creatingProcessRecord(processingState, processId2, 1, versionTagV1);
    processState.putProcess(process1Version1.getKey(), process1Version1);
    processState.putProcess(process1Version2.getKey(), process1Version2);
    processState.putProcess(process2Version1.getKey(), process2Version1);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(process1Version1);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(process1Version2);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(process2Version1);

    // when
    final var deployedProcess1 =
        processState.getProcessByProcessIdAndVersionTag(
            wrapString(processId1), versionTagV1, TENANT_ID);
    final var deployedProcess2 =
        processState.getProcessByProcessIdAndVersionTag(
            wrapString(processId1), versionTagV2, TENANT_ID);
    final var deployedProcess3 =
        processState.getProcessByProcessIdAndVersionTag(
            wrapString(processId2), versionTagV1, TENANT_ID);
    final var deployedProcess4 =
        processState.getProcessByProcessIdAndVersionTag(
            wrapString(processId2), versionTagV2, TENANT_ID);

    // then
    assertThat(deployedProcess1)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process1Version1.getKey());
    assertThat(deployedProcess2)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process1Version2.getKey());
    assertThat(deployedProcess3)
        .isNotNull()
        .extracting(DeployedProcess::getKey)
        .isEqualTo(process2Version1.getKey());
    assertThat(deployedProcess4).isNull();
  }

  @Test
  public void shouldReturnHighestVersionInsteadOfMostRecent() {
    // given
    final String processId = "process";
    processState.putDeployment(creatingDeploymentRecord(processingState, processId, 2));
    processState.putDeployment(creatingDeploymentRecord(processingState, processId, 1));

    // when
    final DeployedProcess latestProcess =
        processState.getLatestProcessVersionByProcessId(wrapString(processId), TENANT_ID);

    // then
    Assertions.assertThat(latestProcess.getVersion()).isEqualTo(2);
  }

  @Test
  public void shouldUpdateProcessState() {
    // given
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);
    final var initialProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());

    // when
    processState.updateProcessState(processRecord, PersistedProcessState.PENDING_DELETION);

    // then
    assertThat(initialProcess.getState()).isEqualTo(PersistedProcessState.ACTIVE);
    final var updatedProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(updatedProcess.getState()).isEqualTo(PersistedProcessState.PENDING_DELETION);
  }

  @Test
  public void shouldListEachProcessDefinitionWithPendingDeletionOnce() {
    // given
    processState.addPendingDeletion(100L, 2);
    processState.addPendingDeletion(100L, 3);
    processState.addPendingDeletion(200L, 2);
    processState.addPendingDeletion(300L, 3);
    processState.removePendingDeletion(300L, 3);

    // when
    final var keys = processState.getPendingDeletionProcessDefinitionKeys();

    // then
    assertThat(keys).containsExactlyInAnyOrder(100L, 200L);
  }

  @Test
  public void shouldRestoreStrayPendingDeletionProcessBackToActive() {
    // given
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);
    processState.updateProcessState(processRecord, PersistedProcessState.PENDING_DELETION);

    // when
    processState.restoreFromPendingDeletion(processRecord.getTenantId(), processDefinitionKey);

    // then
    final var restored =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(restored.getState()).isEqualTo(PersistedProcessState.ACTIVE);
  }

  @Test
  public void shouldRestoreTheByVersionCopyOfAStrayPendingDeletionProcess() {
    // given - the write bug left PENDING_DELETION in both the by-key and the by-version copy
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);
    processState.updateProcessState(processRecord, PersistedProcessState.PENDING_DELETION);

    final var tenantId = new DbString();
    final var processId = new DbString();
    final var version = new DbLong();
    final var tenantAwareKey =
        new DbTenantAwareKey<>(
            tenantId, new DbCompositeKey<>(processId, version), PlacementType.PREFIX);
    final ColumnFamily<DbTenantAwareKey<DbCompositeKey<DbString, DbLong>>, PersistedProcess>
        byVersion =
            zeebeDb.createColumnFamily(
                ZbColumnFamilies.PROCESS_CACHE_BY_ID_AND_VERSION,
                transactionContext,
                tenantAwareKey,
                new PersistedProcess());
    tenantId.wrapString(processRecord.getTenantId());
    processId.wrapString(processRecord.getBpmnProcessId());
    version.wrapLong(processRecord.getVersion());
    final var stale = byVersion.get(tenantAwareKey);
    stale.setState(PersistedProcessState.PENDING_DELETION);
    byVersion.update(tenantAwareKey, stale);

    // when
    processState.restoreFromPendingDeletion(processRecord.getTenantId(), processDefinitionKey);

    // then
    assertThat(byVersion.get(tenantAwareKey).getState()).isEqualTo(PersistedProcessState.ACTIVE);
  }

  @Test
  public void shouldNotRestoreProcessThatIsNotPendingDeletion() {
    // given - an ACTIVE process never touched by the stray PENDING_DELETION bug
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);

    // when
    processState.restoreFromPendingDeletion(processRecord.getTenantId(), processDefinitionKey);

    // then - still ACTIVE, restoring is a no-op
    final var process =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(process.getState()).isEqualTo(PersistedProcessState.ACTIVE);
  }

  @Test
  public void shouldNotRestoreDrainingProcess() {
    // given - DRAINING must never be treated as a stray PENDING_DELETION row
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);
    processState.markDraining(processRecord);

    // when
    processState.restoreFromPendingDeletion(processRecord.getTenantId(), processDefinitionKey);

    // then
    final var process =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(process.getState()).isEqualTo(PersistedProcessState.DRAINING);
  }

  @Test
  public void shouldNotRestoreProcessThatNoLongerExists() {
    // when - restoring a definition key that was never persisted
    processState.restoreFromPendingDeletion(TENANT_ID, 404L);

    // then - no exception, nothing to restore
    final var process = processState.getProcessByKeyAndTenant(404L, TENANT_ID);
    assertThat(process).isNull();
  }

  @Test
  public void shouldReturnFalseWhenProcessDefinitionRestoreHasNotRun() {
    // when
    final boolean hasRun = processState.hasRunProcessDefinitionRestore();

    // then
    assertThat(hasRun).isFalse();
  }

  @Test
  public void shouldReturnTrueAfterProcessDefinitionRestoreIsMarkedAsRun() {
    // given
    processState.markProcessDefinitionRestoreAsRun();

    // when
    final boolean hasRun = processState.hasRunProcessDefinitionRestore();

    // then
    assertThat(hasRun).isTrue();
  }

  @Test
  public void shouldMarkProcessAsDrainingAndKeepItRetrievable() {
    // given
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);

    // when
    processState.markDraining(processRecord);

    // then - the process is still retrievable by key and tenant, now in the DRAINING state
    final var drainingProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(drainingProcess).isNotNull();
    assertThat(drainingProcess.getState()).isEqualTo(PersistedProcessState.DRAINING);
  }

  @Test
  public void shouldGetLatestActiveProcessSkippingDrainingLatest() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markDraining(v2);

    // when
    final var latest =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latest.getKey()).isEqualTo(v2.getKey());
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldSkipDrainingButTreatPendingDeletionAsActiveWhenLookingUpLatestActiveProcess() {
    // given - v3 is draining, v2 is stuck in pending deletion, v1 is ACTIVE
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    final var v3 = creatingProcessRecord(processingState, "processId", 3);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.putProcess(v3.getKey(), v3);
    processState.updateProcessState(v2, PersistedProcessState.PENDING_DELETION);
    processState.markDraining(v3);

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then - draining v3 is skipped, but PENDING_DELETION v2 counts as active and resolves as
    // latest
    assertThat(latestActive.getKey()).isEqualTo(v2.getKey());
  }

  @Test
  public void shouldResolvePendingDeletionLatestAsLatestActiveProcess() {
    // given - the latest version is stuck in PENDING_DELETION
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.updateProcessState(v2, PersistedProcessState.PENDING_DELETION);

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then - the stuck latest resolves rather than falling back to the superseded v1
    assertThat(latestActive.getKey()).isEqualTo(v2.getKey());
  }

  @Test
  public void shouldReturnNullLatestActiveProcessWhenNoActiveVersionRemains() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markDraining(processRecord);

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive).isNull();
  }

  @Test
  public void shouldReportSuspendedOnlyForTheMarkedVersion() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);

    // when
    processState.markSuspended(v1);

    // then - suspension does not touch the lifecycle state
    assertThat(processState.isSuspended(v1.getKey())).isTrue();
    assertThat(processState.isSuspended(v2.getKey())).isFalse();
    assertThat(processState.getProcessByKeyAndTenant(v1.getKey(), TENANT_ID).getState())
        .isEqualTo(PersistedProcessState.ACTIVE);
    assertThat(processState.getProcessByKeyAndTenant(v1.getKey(), TENANT_ID).isActive()).isTrue();
  }

  @Test
  public void shouldRemoveSuspendedMarkerOnlyOfTheGivenVersion() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v1);
    processState.markSuspended(v2);

    // when
    processState.removeSuspended(v1);

    // then
    assertThat(processState.isSuspended(v1.getKey())).isFalse();
    assertThat(processState.isSuspended(v2.getKey())).isTrue();
  }

  @Test
  public void shouldBeIdempotentWhenSuspendingAndResumingTwice() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);

    // when
    processState.markSuspended(processRecord);
    processState.markSuspended(processRecord);
    final var suspended = processState.isSuspended(processRecord.getKey());
    processState.removeSuspended(processRecord);
    processState.removeSuspended(processRecord);

    // then
    assertThat(suspended).isTrue();
    assertThat(processState.isSuspended(processRecord.getKey())).isFalse();
  }

  @Test
  public void shouldKeepPendingDeletionWhenSuspending() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.updateProcessState(processRecord, PersistedProcessState.PENDING_DELETION);

    // when
    processState.markSuspended(processRecord);

    // then
    assertThat(processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getState())
        .isEqualTo(PersistedProcessState.PENDING_DELETION);
  }

  @Test
  public void shouldRemoveSuspendedMarkerWhenMarkingDraining() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markSuspended(processRecord);

    // when
    processState.markDraining(processRecord);

    // then
    assertThat(processState.isSuspended(processRecord.getKey())).isFalse();
    assertThat(processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getState())
        .isEqualTo(PersistedProcessState.DRAINING);
  }

  @Test
  public void shouldRemoveSuspendedMarkerWhenDeletingProcess() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markSuspended(processRecord);

    // when
    processState.deleteProcessAndRepointVersionTag(processRecord);

    // then
    assertThat(processState.isSuspended(processRecord.getKey())).isFalse();
  }

  @Test
  public void shouldStayDrainingAndUnsuspendedWhenResumingAfterDraining() {
    // given - suspended, then deleted: the drain clears the marker
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markSuspended(processRecord);
    processState.markDraining(processRecord);

    // when - a resume that arrives afterwards finds nothing to remove
    processState.removeSuspended(processRecord);

    // then
    assertThat(processState.isSuspended(processRecord.getKey())).isFalse();
    assertThat(processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getState())
        .isEqualTo(PersistedProcessState.DRAINING);
  }

  @Test
  public void shouldKeepSuspendedMarkerWhenRestoringFromPendingDeletion() {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markSuspended(processRecord);
    processState.updateProcessState(processRecord, PersistedProcessState.PENDING_DELETION);

    // when
    processState.restoreFromPendingDeletion(TENANT_ID, processRecord.getKey());

    // then - restore only reverts the lifecycle state, the version is still suspended
    assertThat(processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID).getState())
        .isEqualTo(PersistedProcessState.ACTIVE);
    assertThat(processState.isSuspended(processRecord.getKey())).isTrue();
  }

  @Test
  public void shouldOnlyClearMarkerOfTheDrainingVersion() {
    // given - two suspended versions, one of them is deleted
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v1);
    processState.markSuspended(v2);

    // when
    processState.markDraining(v2);

    // then
    assertThat(processState.isSuspended(v1.getKey())).isTrue();
    assertThat(processState.isSuspended(v2.getKey())).isFalse();
  }

  @Test
  public void shouldSkipSuspendedLatestWhenLookingUpLatestActiveProcess() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v2);

    // when
    final var latest =
        processState.getLatestProcessVersionByProcessId(wrapString("processId"), TENANT_ID);
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latest.getKey()).isEqualTo(v2.getKey());
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldSkipSuspendedAndDrainingVersionsWhenLookingUpLatestActiveProcess() {
    // given - v3 is draining, v2 is suspended, v1 is active
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    final var v3 = creatingProcessRecord(processingState, "processId", 3);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.putProcess(v3.getKey(), v3);
    processState.markSuspended(v2);
    processState.markDraining(v3);

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldResolveOlderVersionAsLatestActiveWhenLatestIsSuspendedAfterCacheMiss() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v2);

    // when
    processState.clearCache();
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldReturnNullLatestActiveProcessWhenEveryVersionIsSuspended() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v1);
    processState.markSuspended(v2);

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive).isNull();
  }

  @Test
  public void shouldSkipSuspendedAndDrainingVersionsWhenFindingLatestActiveProcessBefore() {
    // given - v3 is draining, v2 is suspended, v1 is active
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    final var v3 = creatingProcessRecord(processingState, "processId", 3);
    final var v4 = creatingProcessRecord(processingState, "processId", 4);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.putProcess(v3.getKey(), v3);
    processState.putProcess(v4.getKey(), v4);
    processState.markSuspended(v2);
    processState.markDraining(v3);

    // when
    final var before =
        processState.findLatestActiveProcessVersionBefore(wrapString("processId"), 4, TENANT_ID);

    // then
    assertThat(before).isPresent();
    assertThat(before.get().getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldReturnEmptyWhenEveryVersionBeforeIsSuspended() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    final var v3 = creatingProcessRecord(processingState, "processId", 3);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.putProcess(v3.getKey(), v3);
    processState.markSuspended(v1);
    processState.markSuspended(v2);

    // when
    final var before =
        processState.findLatestActiveProcessVersionBefore(wrapString("processId"), 3, TENANT_ID);

    // then
    assertThat(before).isEmpty();
  }

  @Test
  public void shouldResolveResumedVersionAsLatestActiveProcessAgain() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v2);

    // when
    processState.removeSuspended(v2);
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive.getKey()).isEqualTo(v2.getKey());
  }

  @ParameterizedTest
  @EnumSource(
      value = PersistedProcessState.class,
      names = {"DRAINING", "PENDING_DELETION"})
  public void shouldKeepUpdatedStateWhenReloadingByVersionAfterCacheMiss(
      final PersistedProcessState state) {
    // given
    final var processRecord = creatingProcessRecord(processingState);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.updateProcessState(processRecord, state);

    // when - the cached definition is gone, e.g. reclaimed by the GC
    processState.clearCache();
    final var byVersion =
        processState.getProcessByProcessIdAndVersion(
            wrapString("processId"), processRecord.getVersion(), TENANT_ID);

    // then - the version lookup also refills the key cache, which must not regress either
    final var byKey = processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID);
    assertThat(byVersion.getState()).isEqualTo(state);
    assertThat(byKey.getState()).isEqualTo(state);
  }

  @Test
  public void shouldNotResolveDrainingLatestAsLatestActiveAfterCacheMiss() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markDraining(v2);

    // when - the cached definitions are gone, e.g. reclaimed by the GC
    processState.clearCache();
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);

    // then
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
  }

  @Test
  public void shouldFindLatestActiveVersionPastManySuspendedNewerVersions() {
    // given - v1 is active, every newer version is suspended
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    processState.putProcess(v1.getKey(), v1);
    for (int version = 2; version <= 50; version++) {
      final var suspended = creatingProcessRecord(processingState, "processId", version);
      processState.putProcess(suspended.getKey(), suspended);
      processState.markSuspended(suspended);
    }
    processState.clearCache();

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);
    final var before =
        processState.findLatestActiveProcessVersionBefore(wrapString("processId"), 50, TENANT_ID);

    // then
    assertThat(latestActive.getKey()).isEqualTo(v1.getKey());
    assertThat(before).hasValueSatisfying(p -> assertThat(p.getKey()).isEqualTo(v1.getKey()));
    assertThat(
            processState
                .getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 25, TENANT_ID)
                .getProcess())
        .isNull();
  }

  @Test
  public void shouldReturnExecutableProcessWhenWalkingPastSuspendedVersions() {
    // given - versions not in the cache are only checked by their metadata on the way
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.markSuspended(v2);
    processState.clearCache();

    // when
    final var latestActive =
        processState.getLatestActiveProcessVersionByProcessId(wrapString("processId"), TENANT_ID);
    final var before =
        processState.findLatestActiveProcessVersionBefore(wrapString("processId"), 2, TENANT_ID);

    // then - the version found can start instances, so it comes with its model
    assertThat(latestActive.getProcess()).isNotNull();
    assertThat(latestActive.getProcess().getElementById(wrapString("test"))).isNotNull();
    assertThat(before).hasValueSatisfying(p -> assertThat(p.getProcess()).isNotNull());
  }

  @Test
  public void shouldReadProcessMetadataWithoutModelAfterCacheMiss() {
    // given
    final var processRecord = creatingProcessRecord(processingState, "processId", 1, "v1.0");
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.clearCache();

    // when
    final var byVersion =
        processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    final var byKey =
        processState.getProcessMetadataByKeyAndTenant(processRecord.getKey(), TENANT_ID);

    // then
    for (final var metadata : List.of(byVersion, byKey)) {
      assertThat(metadata.getKey()).isEqualTo(processRecord.getKey());
      assertThat(metadata.getVersion()).isEqualTo(1);
      assertThat(metadata.getVersionTag()).isEqualTo("v1.0");
      assertThat(BufferUtil.bufferAsString(metadata.getBpmnProcessId())).isEqualTo("processId");
      assertThat(BufferUtil.bufferAsString(metadata.getResourceName())).isEqualTo("process.bpmn");
      assertThat(metadata.getTenantId()).isEqualTo(TENANT_ID);
      assertThat(metadata.getDeploymentKey()).isEqualTo(processRecord.getDeploymentKey());
      assertThat(metadata.getState()).isEqualTo(PersistedProcessState.ACTIVE);
      assertThat(metadata.getProcess()).isNull();
      assertThat(metadata.getResource().capacity()).isZero();
    }
  }

  @Test
  public void shouldReadCurrentStateAsProcessMetadataByVersion() {
    // given - the by-version copy still holds the state at deployment
    final var processRecord = creatingProcessRecord(processingState, "processId", 1);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.markDraining(processRecord);
    processState.clearCache();

    // when
    final var metadata =
        processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);

    // then
    assertThat(metadata.getState()).isEqualTo(PersistedProcessState.DRAINING);
  }

  @Test
  public void shouldKeepProcessMetadataWhenReadingAnotherVersion() {
    // given
    final var v1 = creatingProcessRecord(processingState, "processId", 1);
    final var v2 = creatingProcessRecord(processingState, "processId", 2);
    processState.putProcess(v1.getKey(), v1);
    processState.putProcess(v2.getKey(), v2);
    processState.clearCache();

    // when
    final var metadataV1 =
        processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 2, TENANT_ID);

    // then
    assertThat(metadataV1.getKey()).isEqualTo(v1.getKey());
    assertThat(metadataV1.getVersion()).isEqualTo(1);
  }

  @Test
  public void shouldReturnExecutableProcessAfterReadingItsMetadata() {
    // given
    final var processRecord = creatingProcessRecord(processingState, "processId", 1);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.clearCache();
    processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    processState.getProcessMetadataByKeyAndTenant(processRecord.getKey(), TENANT_ID);

    // when
    final var byVersion =
        processState.getProcessByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    final var byKey = processState.getProcessByKeyAndTenant(processRecord.getKey(), TENANT_ID);

    // then - reading the metadata left nothing without a model in the cache
    assertThat(byVersion.getProcess()).isNotNull();
    assertThat(byKey.getProcess()).isNotNull();
  }

  @Test
  public void shouldReturnNullProcessMetadataForUnknownProcess() {
    // when
    final var byVersion =
        processState.getProcessMetadataByProcessIdAndVersion(wrapString("processId"), 1, TENANT_ID);
    final var byKey = processState.getProcessMetadataByKeyAndTenant(123L, TENANT_ID);

    // then
    assertThat(byVersion).isNull();
    assertThat(byKey).isNull();
  }

  @Test
  public void shouldRememberDeleteHistoryIntentWhileDraining() {
    // given
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);

    // when - the deletion that started the draining requested history deletion
    processState.markDraining(processRecord.setDeleteHistory(true));

    // then - the intent is readable once the definition has drained, much later
    final var drainingProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(drainingProcess.isDeleteHistory()).isTrue();
  }

  @Test
  public void shouldNotRememberDeleteHistoryIntentWhenNotRequested() {
    // given
    final long processDefinitionKey = 100L;
    final var processRecord = creatingProcessRecord(processingState).setKey(processDefinitionKey);
    processState.putProcess(processDefinitionKey, processRecord);

    // when - the deletion did not request history deletion
    processState.markDraining(processRecord);

    // then
    final var drainingProcess =
        processState.getProcessByKeyAndTenant(processDefinitionKey, processRecord.getTenantId());
    assertThat(drainingProcess.isDeleteHistory()).isFalse();
  }

  @Test
  public void shouldNotApplyDeleteHistoryIntentToAnotherDefinition() {
    // given - a draining definition whose history must be deleted
    final var drainingRecord = creatingProcessRecord(processingState, "drainingProcess");
    processState.putProcess(drainingRecord.getProcessDefinitionKey(), drainingRecord);
    processState.markDraining(drainingRecord.setDeleteHistory(true));

    // when - another definition is deployed afterwards
    final var otherRecord = creatingProcessRecord(processingState, "otherProcess");
    processState.putProcess(otherRecord.getProcessDefinitionKey(), otherRecord);

    // then - it does not inherit the other definition's history deletion intent
    final var otherProcess =
        processState.getProcessByKeyAndTenant(
            otherRecord.getProcessDefinitionKey(), otherRecord.getTenantId());
    assertThat(otherProcess.isDeleteHistory()).isFalse();
  }

  @Test
  public void shouldDeleteLatestProcess() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var processRecord = creatingProcessRecord(processingState, processId, 1, "v1.0");
    final var processDefinitionKey = processRecord.getProcessDefinitionKey();
    processState.putProcess(processDefinitionKey, processRecord);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(processRecord);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(processRecord);

    // when
    processState.deleteProcess(processRecord);

    // then
    assertThat(
            processState.getProcessByKeyAndTenant(
                processDefinitionKey, processRecord.getTenantId()))
        .isNull();
    assertThat(
            processState.getLatestProcessVersionByProcessId(
                BufferUtil.wrapString(processId), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 1, TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), processRecord.getDeploymentKey(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), processRecord.getVersionTag(), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestVersionDigest(BufferUtil.wrapString(processId), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestProcessVersion(processId, TENANT_ID)).isEqualTo(0);
    assertThat(processState.getNextProcessVersion(processId, TENANT_ID)).isEqualTo(2);
  }

  @Test
  public void shouldDeleteOldProcess() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var oldProcess =
        creatingProcessRecord(processingState, processId, 1, "v1.0")
            .setChecksum(wrapString("oldChecksum"));
    final var newProcess =
        creatingProcessRecord(processingState, processId, 2, "v2.0")
            .setChecksum(wrapString("newChecksum"));
    final var oldDefinitionKey = oldProcess.getProcessDefinitionKey();
    final var newDefinitionKey = newProcess.getProcessDefinitionKey();
    processState.putProcess(oldDefinitionKey, oldProcess);
    processState.putProcess(newDefinitionKey, newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(newProcess);

    // when
    processState.deleteProcess(oldProcess);

    // then
    assertThat(processState.getProcessByKeyAndTenant(oldDefinitionKey, oldProcess.getTenantId()))
        .isNull();
    assertThat(
            processState.getLatestProcessVersionByProcessId(
                BufferUtil.wrapString(processId), TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(newDefinitionKey);
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 1, TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 2, TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), oldProcess.getDeploymentKey(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), newProcess.getDeploymentKey(), TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), oldProcess.getVersionTag(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), newProcess.getVersionTag(), TENANT_ID))
        .isNotNull();
    assertThat(processState.getLatestVersionDigest(BufferUtil.wrapString(processId), TENANT_ID))
        .isEqualTo(wrapString("newChecksum"));
    assertThat(processState.getLatestProcessVersion(processId, TENANT_ID)).isEqualTo(2);
    assertThat(processState.getNextProcessVersion(processId, TENANT_ID)).isEqualTo(3);
  }

  @Test
  public void shouldDeleteNewProcess() {
    // given
    final String processId = "processId";
    final var oldProcess =
        creatingProcessRecord(processingState, processId, 1, "v1.0")
            .setChecksum(wrapString("oldChecksum"));
    final var newProcess =
        creatingProcessRecord(processingState, processId, 2, "v2.0")
            .setChecksum(wrapString("newChecksum"));
    final var oldDefinitionKey = oldProcess.getProcessDefinitionKey();
    final var newDefinitionKey = newProcess.getProcessDefinitionKey();
    processState.putProcess(oldDefinitionKey, oldProcess);
    processState.putProcess(newDefinitionKey, newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(newProcess);

    // when
    processState.deleteProcess(newProcess);

    // then
    assertThat(processState.getProcessByKeyAndTenant(newDefinitionKey, newProcess.getTenantId()))
        .isNull();
    assertThat(
            processState.getLatestProcessVersionByProcessId(
                BufferUtil.wrapString(processId), TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(oldDefinitionKey);
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 1, TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 2, TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), oldProcess.getDeploymentKey(), TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), newProcess.getDeploymentKey(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), oldProcess.getVersionTag(), TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), newProcess.getVersionTag(), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestVersionDigest(BufferUtil.wrapString(processId), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestProcessVersion(processId, TENANT_ID)).isEqualTo(1);
    assertThat(processState.getNextProcessVersion(processId, TENANT_ID)).isEqualTo(3);
  }

  @Test
  public void shouldDeleteMidProcessBeforeLatestProcess() {
    // given
    final String processId = "processId";
    final var oldProcess =
        creatingProcessRecord(processingState, processId, 1, "v1.0")
            .setChecksum(wrapString("oldChecksum"));
    final var midProcess =
        creatingProcessRecord(processingState, processId, 2, "v2.0")
            .setChecksum(wrapString("midChecksum"));
    final var newProcess =
        creatingProcessRecord(processingState, processId, 3, "v3.0")
            .setChecksum(wrapString("newChecksum"));
    final var oldDefinitionKey = oldProcess.getProcessDefinitionKey();
    final var midDefinitionKey = midProcess.getProcessDefinitionKey();
    final var newDefinitionKey = newProcess.getProcessDefinitionKey();
    processState.putProcess(oldDefinitionKey, oldProcess);
    processState.putProcess(midDefinitionKey, midProcess);
    processState.putProcess(newDefinitionKey, newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(midProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndDeploymentKey(newProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(oldProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(midProcess);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(newProcess);

    // when
    processState.deleteProcess(midProcess);
    processState.deleteProcess(newProcess);

    // then
    assertThat(processState.getProcessByKeyAndTenant(midDefinitionKey, midProcess.getTenantId()))
        .isNull();
    assertThat(processState.getProcessByKeyAndTenant(newDefinitionKey, midProcess.getTenantId()))
        .isNull();
    assertThat(
            processState.getLatestProcessVersionByProcessId(
                BufferUtil.wrapString(processId), TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(oldDefinitionKey);
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 1, TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 2, TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersion(
                BufferUtil.wrapString(processId), 3, TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), oldProcess.getDeploymentKey(), TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), midProcess.getDeploymentKey(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndDeploymentKey(
                BufferUtil.wrapString(processId), newProcess.getDeploymentKey(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), oldProcess.getVersionTag(), TENANT_ID))
        .isNotNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), midProcess.getVersionTag(), TENANT_ID))
        .isNull();
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                BufferUtil.wrapString(processId), newProcess.getVersionTag(), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestVersionDigest(BufferUtil.wrapString(processId), TENANT_ID))
        .isNull();
    assertThat(processState.getLatestProcessVersion(processId, TENANT_ID)).isEqualTo(1);
    assertThat(processState.getNextProcessVersion(processId, TENANT_ID)).isEqualTo(4);
  }

  @Test
  public void shouldKeepVersionTagLookupWhenDeletingOlderVersionWithSameTag() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var v1 = putProcessWithVersionTag(processId, 1, "shared");
    final var v2 = putProcessWithVersionTag(processId, 2, "shared");

    // when
    processState.deleteProcessAndRepointVersionTag(v1);

    // then
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                wrapString(processId), "shared", TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(v2.getProcessDefinitionKey());
  }

  @Test
  public void shouldFallBackToPreviousVersionWithSameTagWhenDeletingLatestVersionWithTag() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var v1 = putProcessWithVersionTag(processId, 1, "shared");
    putProcessWithVersionTag(processId, 2, "other");
    final var v3 = putProcessWithVersionTag(processId, 3, "shared");
    putProcessWithVersionTag(processId, 4, "other");

    // when
    processState.deleteProcessAndRepointVersionTag(v3);

    // then
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                wrapString(processId), "shared", TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(v1.getProcessDefinitionKey());
  }

  @Test
  public void shouldRemoveVersionTagLookupWhenDeletingLastVersionWithTag() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var v1 = putProcessWithVersionTag(processId, 1, "shared");
    final var v2 = putProcessWithVersionTag(processId, 2, "shared");

    // when
    processState.deleteProcessAndRepointVersionTag(v2);
    processState.deleteProcessAndRepointVersionTag(v1);

    // then
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(
                wrapString(processId), "shared", TENANT_ID))
        .isNull();
  }

  @Test
  public void shouldNotChangeVersionTagLookupOfOtherTagWhenDeletingVersion() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var v1 = putProcessWithVersionTag(processId, 1, "a");
    final var v2 = putProcessWithVersionTag(processId, 2, "b");

    // when
    processState.deleteProcessAndRepointVersionTag(v2);

    // then
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(wrapString(processId), "a", TENANT_ID))
        .extracting(DeployedProcess::getKey)
        .isEqualTo(v1.getProcessDefinitionKey());
    assertThat(
            processState.getProcessByProcessIdAndVersionTag(wrapString(processId), "b", TENANT_ID))
        .isNull();
  }

  private ProcessRecord putProcessWithVersionTag(
      final String processId, final int version, final String versionTag) {
    final var processRecord =
        creatingProcessRecord(processingState, processId, version, versionTag);
    processState.putProcess(processRecord.getKey(), processRecord);
    processState.storeProcessDefinitionKeyByProcessIdAndVersionTag(processRecord);
    return processRecord;
  }

  @Test
  public void shouldAddProcessAfterOnlyVersionIsDeleted() {
    // given
    final String processId = Strings.newRandomValidBpmnId();
    final var oldProcessRecord = creatingProcessRecord(processingState, processId, 1);
    final var oldProcessDefinitionKey = oldProcessRecord.getProcessDefinitionKey();
    final var newProcessRecord = creatingProcessRecord(processingState, processId, 2);
    final var newProcessDefinitionKey = newProcessRecord.getProcessDefinitionKey();
    processState.putProcess(oldProcessDefinitionKey, oldProcessRecord);
    processState.deleteProcess(oldProcessRecord);

    // when
    processState.putProcess(newProcessDefinitionKey, newProcessRecord);

    // then
    final DeployedProcess deployedProcess =
        processState.getProcessByProcessIdAndVersion(wrapString(processId), 2, TENANT_ID);

    assertThat(deployedProcess).isNotNull();
    assertThat(deployedProcess.getBpmnProcessId()).isEqualTo(wrapString(processId));
    assertThat(deployedProcess.getVersion()).isEqualTo(2);
    assertThat(deployedProcess.getKey()).isEqualTo(newProcessDefinitionKey);
    assertThat(deployedProcess.getResource()).isEqualTo(newProcessRecord.getResourceBuffer());
    assertThat(deployedProcess.getResourceName())
        .isEqualTo(newProcessRecord.getResourceNameBuffer());

    final var processByKey =
        processState.getProcessByKeyAndTenant(
            newProcessRecord.getKey(), newProcessRecord.getTenantId());
    assertThat(processByKey).isNotNull();
    assertThat(processByKey.getBpmnProcessId()).isEqualTo(wrapString(processId));
    assertThat(processByKey.getVersion()).isEqualTo(2);
    assertThat(processByKey.getKey()).isEqualTo(newProcessDefinitionKey);
    assertThat(processByKey.getResource()).isEqualTo(newProcessRecord.getResourceBuffer());
    assertThat(processByKey.getResourceName()).isEqualTo(newProcessRecord.getResourceNameBuffer());

    assertThat(processState.getLatestProcessVersion(processId, TENANT_ID)).isEqualTo(2);
    assertThat(processState.getNextProcessVersion(processId, TENANT_ID)).isEqualTo(3);
  }

  @Test
  public void shouldIterateThroughAllProcesses() {
    // given
    final var process1 = creatingProcessRecord(processingState, "process1", 1);
    final var process2 = creatingProcessRecord(processingState, "process2", 1);
    final var process3 = creatingProcessRecord(processingState, "process3", 1);
    processState.putProcess(process1.getKey(), process1);
    processState.putProcess(process2.getKey(), process2);
    processState.putProcess(process3.getKey(), process3);
    final var visitor = mock(LongConsumer.class);

    // when
    processState.forEachProcess(
        null,
        (process) -> {
          visitor.accept(process.getKey());
          return true;
        });

    // then
    verify(visitor).accept(process1.getKey());
    verify(visitor).accept(process2.getKey());
    verify(visitor).accept(process3.getKey());
  }

  @Test
  public void shouldSkipBeforeIteratingThroughProcesses() {
    // given
    final var process1 = creatingProcessRecord(processingState, "process1", 1);
    final var process2 = creatingProcessRecord(processingState, "process2", 1);
    final var process3 = creatingProcessRecord(processingState, "process3", 1);
    processState.putProcess(process1.getKey(), process1);
    processState.putProcess(process2.getKey(), process2);
    processState.putProcess(process3.getKey(), process3);
    final var visitor = mock(PersistedProcessVisitor.class);
    when(visitor.visit(any())).thenReturn(true);

    // when
    processState.forEachProcess(
        new ProcessIdentifier(process1.getTenantId(), process1.getProcessDefinitionKey()), visitor);

    // then
    verify(visitor, times(2)).visit(any());
  }

  @Test
  public void shouldSetDeploymentKey() {
    // given
    final var noDeploymentKey = -1L;
    final var someDeploymentKey = 1L;
    final var process1 =
        creatingProcessRecord(processingState, "process1", 1).setDeploymentKey(noDeploymentKey);
    processState.putProcess(process1.getKey(), process1);
    final var initialDeploymentKey =
        processState
            .getProcessByKeyAndTenant(process1.getKey(), process1.getTenantId())
            .getDeploymentKey();

    // when
    processState.setMissingDeploymentKey(process1.getTenantId(), process1.getKey(), 1L);

    // then
    final var updatedDeploymentKey =
        processState
            .getProcessByKeyAndTenant(process1.getKey(), process1.getTenantId())
            .getDeploymentKey();

    assertThat(initialDeploymentKey).isEqualTo(noDeploymentKey);
    assertThat(updatedDeploymentKey).isEqualTo(someDeploymentKey);
  }

  @Test
  public void shouldSetDeploymentKeyPersistently() {
    // given
    final var noDeploymentKey = -1L;
    final var someDeploymentKey = 1L;
    final var process =
        creatingProcessRecord(processingState, "process1", 1).setDeploymentKey(noDeploymentKey);
    processState.putProcess(process.getKey(), process);
    final var initialDeploymentKey =
        processState
            .getProcessByKeyAndTenant(process.getKey(), process.getTenantId())
            .getDeploymentKey();
    processState.setMissingDeploymentKey(process.getTenantId(), process.getKey(), 1L);

    // when
    processState.clearCache();

    // then
    final var updatedDeploymentKey =
        processState
            .getProcessByKeyAndTenant(process.getKey(), process.getTenantId())
            .getDeploymentKey();

    assertThat(initialDeploymentKey).isEqualTo(noDeploymentKey);
    assertThat(updatedDeploymentKey).isEqualTo(someDeploymentKey);
  }

  @Test
  public void shouldFindProcessByDeploymentKeyAfterUpdating() {
    // given
    final var noDeploymentKey = -1L;
    final var someDeploymentKey = 1L;
    final var process =
        creatingProcessRecord(processingState, "process1", 1).setDeploymentKey(noDeploymentKey);
    processState.putProcess(process.getKey(), process);

    final var initialLookupByDeploymentKey =
        processState.getProcessByProcessIdAndDeploymentKey(
            process.getBpmnProcessIdBuffer(), someDeploymentKey, process.getTenantId());

    // when
    processState.setMissingDeploymentKey(process.getTenantId(), process.getKey(), 1L);

    // then
    final var lookupAfterUpdating =
        processState.getProcessByProcessIdAndDeploymentKey(
            process.getBpmnProcessIdBuffer(), someDeploymentKey, process.getTenantId());

    assertThat(initialLookupByDeploymentKey).isNull();
    assertThat(lookupAfterUpdating.getKey()).isEqualTo(process.getKey());
  }

  public static DeploymentRecord creatingDeploymentRecord(
      final MutableProcessingState processingState) {
    return creatingDeploymentRecord(processingState, "processId");
  }

  public static DeploymentRecord creatingDeploymentRecord(
      final MutableProcessingState processingState, final String processId) {
    final MutableProcessState processState = processingState.getProcessState();
    final int version = processState.getNextProcessVersion(processId, TENANT_ID);
    return creatingDeploymentRecord(processingState, processId, version);
  }

  public static DeploymentRecord creatingDeploymentRecord(
      final MutableProcessingState processingState, final String processId, final int version) {
    final BpmnModelInstance modelInstance =
        Bpmn.createExecutableProcess(processId)
            .startEvent()
            .serviceTask(
                "test",
                task -> {
                  task.zeebeJobType("type");
                })
            .endEvent()
            .done();

    final var deploymentRecord = new DeploymentRecord();
    final String resourceName = "process.bpmn";
    final var resource = wrapString(Bpmn.convertToString(modelInstance));
    final var checksum = wrapString("checksum");
    deploymentRecord
        .setTenantId(TENANT_ID)
        .resources()
        .add()
        .setResourceName(wrapString(resourceName))
        .setResource(resource);

    final KeyGenerator keyGenerator = processingState.getKeyGenerator();
    final long key = keyGenerator.nextKey();

    deploymentRecord
        .processesMetadata()
        .add()
        .setBpmnProcessId(BufferUtil.wrapString(processId))
        .setVersion(version)
        .setKey(key)
        .setResourceName(resourceName)
        .setChecksum(checksum)
        .setTenantId(TENANT_ID);

    return deploymentRecord;
  }

  private static ExecutableProcess transform(final ProcessRecord processRecord) {
    final var modelInstance =
        Bpmn.readModelFromStream(new DirectBufferInputStream(processRecord.getResourceBuffer()));
    return BpmnFactory.createTransformer(InstantSource.system(), ExpressionLanguageMetrics.noop())
        .transformDefinitions(modelInstance)
        .getFirst();
  }

  public static ProcessRecord creatingProcessRecord(final MutableProcessingState processingState) {
    return creatingProcessRecord(processingState, "processId");
  }

  public static ProcessRecord creatingProcessRecord(
      final MutableProcessingState processingState, final String processId) {
    final MutableProcessState processState = processingState.getProcessState();
    final int version = processState.getNextProcessVersion(processId, TENANT_ID);
    return creatingProcessRecord(processingState, processId, version, null);
  }

  public static ProcessRecord creatingProcessRecord(
      final MutableProcessingState processingState, final String processId, final int version) {
    return creatingProcessRecord(processingState, processId, version, null);
  }

  public static ProcessRecord creatingProcessRecord(
      final MutableProcessingState processingState,
      final String processId,
      final int version,
      final String versionTag) {
    final var processBuilder = Bpmn.createExecutableProcess(processId);
    if (versionTag != null) {
      processBuilder.versionTag(versionTag);
    }
    final BpmnModelInstance modelInstance =
        processBuilder
            .startEvent("startEvent")
            .serviceTask("test", task -> task.zeebeJobType("type"))
            .endEvent("endEvent")
            .done();
    final var processRecord = new ProcessRecord();
    final String resourceName = "process.bpmn";
    final var resource = wrapString(Bpmn.convertToString(modelInstance));
    final var checksum = wrapString("checksum");

    final KeyGenerator keyGenerator = processingState.getKeyGenerator();
    final long key = keyGenerator.nextKey();

    processRecord
        .setResourceName(wrapString(resourceName))
        .setResource(resource)
        .setBpmnProcessId(BufferUtil.wrapString(processId))
        .setVersion(version)
        .setKey(key)
        .setResourceName(resourceName)
        .setChecksum(checksum)
        .setTenantId(TENANT_ID)
        .setDeploymentKey(keyGenerator.nextKey());
    if (versionTag != null) {
      processRecord.setVersionTag(versionTag);
    }

    return processRecord;
  }

  @Test
  public void shouldNotHavePendingDeletionInitially() {
    // when - nothing recorded

    // then
    assertThat(processState.hasPendingDeletion(1L)).isFalse();
    assertThat(processState.hasPendingDeletion(1L, 2)).isFalse();
  }

  @Test
  public void shouldAddPendingDeletion() {
    // when
    processState.addPendingDeletion(1L, 2);

    // then
    assertThat(processState.hasPendingDeletion(1L, 2)).isTrue();
    assertThat(processState.hasPendingDeletion(1L)).isTrue();
  }

  @Test
  public void shouldTrackPendingDeletionsPerPartitionIndependently() {
    // when
    processState.addPendingDeletion(1L, 2);
    processState.addPendingDeletion(1L, 3);

    // then
    assertThat(processState.hasPendingDeletion(1L, 2)).isTrue();
    assertThat(processState.hasPendingDeletion(1L, 3)).isTrue();
    assertThat(processState.hasPendingDeletion(1L, 4)).isFalse();
  }

  @Test
  public void shouldScopePendingDeletionsPerProcessDefinition() {
    // when
    processState.addPendingDeletion(1L, 2);

    // then - another definition is unaffected
    assertThat(processState.hasPendingDeletion(1L)).isTrue();
    assertThat(processState.hasPendingDeletion(99L)).isFalse();
    assertThat(processState.hasPendingDeletion(99L, 2)).isFalse();
  }

  @Test
  public void shouldRemovePendingDeletion() {
    // given
    processState.addPendingDeletion(1L, 2);
    processState.addPendingDeletion(1L, 3);

    // when
    processState.removePendingDeletion(1L, 2);

    // then
    assertThat(processState.hasPendingDeletion(1L, 2)).isFalse();
    assertThat(processState.hasPendingDeletion(1L, 3)).isTrue();
    assertThat(processState.hasPendingDeletion(1L)).isTrue();
  }

  @Test
  public void shouldReportNoPendingDeletionOnceAllPartitionsRemoved() {
    // given
    processState.addPendingDeletion(1L, 2);
    processState.addPendingDeletion(1L, 3);

    // when
    processState.removePendingDeletion(1L, 2);
    processState.removePendingDeletion(1L, 3);

    // then
    assertThat(processState.hasPendingDeletion(1L)).isFalse();
  }

  @Test
  public void shouldRejectRemovingPendingDeletionThatDoesNotExist() {
    // given
    processState.addPendingDeletion(1L, 2);

    // when - removing a partition that was never recorded
    // then
    assertThatThrownBy(() -> processState.removePendingDeletion(1L, 99))
        .isInstanceOf(ZeebeDbInconsistentException.class);
  }
}
