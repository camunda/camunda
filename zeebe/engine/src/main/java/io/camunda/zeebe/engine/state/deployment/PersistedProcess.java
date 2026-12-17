/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.deployment;

import static io.camunda.zeebe.util.buffer.BufferUtil.bufferAsString;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.engine.processing.deployment.model.transformation.TransformerSlot;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ArrayProperty;
import io.camunda.zeebe.msgpack.property.BinaryProperty;
import io.camunda.zeebe.msgpack.property.BooleanProperty;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord;
import io.camunda.zeebe.protocol.impl.record.value.deployment.ProcessRecord.TransformerVersion;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.ProjectionOf;
import io.camunda.zeebe.util.collection.Tuple;
import java.util.EnumMap;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;

public final class PersistedProcess extends UnpackedObject
    implements DbValue, ProjectionOf<Tuple<ProcessRecord, Long>, PersistedProcess> {

  private static final DirectBuffer EMPTY_RESOURCE = new UnsafeBuffer(new byte[0]);
  private static final long NO_DEPLOYMENT_KEY = -1L;
  private final IntegerProperty versionProp = new IntegerProperty("version", -1);
  private final LongProperty keyProp = new LongProperty("key", -1L);
  private final StringProperty bpmnProcessIdProp = new StringProperty("bpmnProcessId");
  private final StringProperty resourceNameProp = new StringProperty("resourceName");
  private final BinaryProperty resourceProp = new BinaryProperty("resource");
  private final EnumProperty<PersistedProcessState> stateProp =
      new EnumProperty<>("state", PersistedProcessState.class, PersistedProcessState.ACTIVE);
  private final StringProperty tenantIdProp =
      new StringProperty("tenantId", TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  private final LongProperty deploymentKeyProp =
      new LongProperty("deploymentKey", NO_DEPLOYMENT_KEY);
  private final StringProperty versionTagProp = new StringProperty("versionTag", "");
  private final ArrayProperty<TransformerVersion> transformerVersionsProp =
      new ArrayProperty<>("transformerVersions", TransformerVersion::new);
  private final BooleanProperty deleteHistoryProp = new BooleanProperty("deleteHistory", false);

  public PersistedProcess() {
    super(11);
    declareProperty(versionProp)
        .declareProperty(keyProp)
        .declareProperty(bpmnProcessIdProp)
        .declareProperty(resourceNameProp)
        .declareProperty(resourceProp)
        .declareProperty(stateProp)
        .declareProperty(tenantIdProp)
        .declareProperty(deploymentKeyProp)
        .declareProperty(versionTagProp)
        .declareProperty(transformerVersionsProp)
        .declareProperty(deleteHistoryProp);
  }

  @Override
  public PersistedProcess wrap(final Tuple<ProcessRecord, Long> source) {
    wrap(source.getLeft(), source.getRight());
    return this;
  }

  public void wrap(final ProcessRecord processRecord, final long processDefinitionKey) {
    reset();
    bpmnProcessIdProp.setValue(processRecord.getBpmnProcessIdBuffer());
    resourceNameProp.setValue(processRecord.getResourceNameBuffer());
    resourceProp.setValue(processRecord.getResourceBuffer());

    versionProp.setValue(processRecord.getVersion());
    keyProp.setValue(processDefinitionKey);
    tenantIdProp.setValue(processRecord.getTenantId());
    deploymentKeyProp.setValue(processRecord.getDeploymentKey());
    versionTagProp.setValue(processRecord.getVersionTag());

    processRecord
        .getTransformerVersions()
        .forEach(
            (slotId, version) -> {
              final var entry = transformerVersionsProp.add();
              entry.setSlotId(slotId);
              entry.setVersion(version);
            });
  }

  /**
   * Returns an independent copy of everything but the BPMN resource, which is left empty. For
   * readers that only need the metadata, this avoids copying the resource, the largest part of the
   * process.
   */
  public PersistedProcess copyWithoutResource() {
    // a view of its own, because the property rewraps the view it returns on the next set
    final DirectBuffer resource = new UnsafeBuffer(getResource());
    resourceProp.setValue(EMPTY_RESOURCE);
    try {
      final var buffer = new UnsafeBuffer(new byte[getLength()]);
      write(buffer, 0);
      final var copy = new PersistedProcess();
      copy.wrap(buffer, 0, buffer.capacity());
      return copy;
    } finally {
      resourceProp.setValue(resource);
    }
  }

  /**
   * Returns the per-slot transformer versions frozen at deploy time. Only slots with versions
   * greater than the default (1) are stored; absent slots resolve to version 1.
   */
  public Map<TransformerSlot, Integer> getTransformerVersions() {
    final Map<TransformerSlot, Integer> result = new EnumMap<>(TransformerSlot.class);
    for (final TransformerVersion entry : transformerVersionsProp) {
      final TransformerSlot slot = TransformerSlot.fromId(entry.getSlotId());
      result.put(slot, entry.getVersion());
    }
    return result;
  }

  public int getVersion() {
    return versionProp.getValue();
  }

  public String getVersionTag() {
    return bufferAsString(versionTagProp.getValue());
  }

  public long getKey() {
    return keyProp.getValue();
  }

  public DirectBuffer getBpmnProcessId() {
    return bpmnProcessIdProp.getValue();
  }

  public DirectBuffer getResourceName() {
    return resourceNameProp.getValue();
  }

  public DirectBuffer getResource() {
    return resourceProp.getValue();
  }

  public PersistedProcessState getState() {
    return stateProp.getValue();
  }

  public PersistedProcess setState(final PersistedProcessState state) {
    stateProp.setValue(state);
    return this;
  }

  public boolean isDeleteHistory() {
    return deleteHistoryProp.getValue();
  }

  public PersistedProcess setDeleteHistory(final boolean deleteHistory) {
    deleteHistoryProp.setValue(deleteHistory);
    return this;
  }

  public String getTenantId() {
    return bufferAsString(tenantIdProp.getValue());
  }

  public PersistedProcess setTenantId(final String tenantId) {
    tenantIdProp.setValue(tenantId);
    return this;
  }

  public boolean hasDeploymentKey() {
    return deploymentKeyProp.getValue() != NO_DEPLOYMENT_KEY;
  }

  public long getDeploymentKey() {
    return deploymentKeyProp.getValue();
  }

  public PersistedProcess setDeploymentKey(final long deploymentKey) {
    deploymentKeyProp.setValue(deploymentKey);
    return this;
  }

  public enum PersistedProcessState {
    ACTIVE(0),
    PENDING_DELETION(1),
    DRAINING(2);

    byte value;

    PersistedProcessState(final int value) {
      this.value = (byte) value;
    }
  }
}
