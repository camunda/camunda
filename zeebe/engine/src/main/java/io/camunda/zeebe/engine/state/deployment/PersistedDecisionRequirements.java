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
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.deployment.DecisionRequirementsRecord;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.ProjectionOf;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class PersistedDecisionRequirements
    extends MsgpackBufferValue<PersistedDecisionRequirements>
    implements DbValue, ProjectionOf<DecisionRequirementsRecord, PersistedDecisionRequirements> {

  final RequiredBuffer decisionRequirementsId = new RequiredBuffer();
  final RequiredBuffer decisionRequirementsName = new RequiredBuffer();
  final RequiredInt decisionRequirementsVersion = new RequiredInt();
  final RequiredLong decisionRequirementsKey = new RequiredLong();
  final RequiredBuffer resourceName = new RequiredBuffer();

  @Binary final RequiredBuffer checksum = new RequiredBuffer();

  @Binary final RequiredBuffer resource = new RequiredBuffer();

  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  long deploymentKey = -1L;
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public PersistedDecisionRequirements wrap(final DecisionRequirementsRecord record) {
    decisionRequirementsId.set(record.getDecisionRequirementsIdBuffer());
    decisionRequirementsName.set(record.getDecisionRequirementsNameBuffer());
    decisionRequirementsVersion.set(record.getDecisionRequirementsVersion());
    decisionRequirementsKey.set(record.getDecisionRequirementsKey());
    resourceName.set(record.getResourceNameBuffer());
    checksum.set(record.getChecksumBuffer());
    resource.set(record.getResourceBuffer());
    tenantId = BufferUtil.wrapString(record.getTenantId());
    deploymentKey = record.getDeploymentKey();
    return this;
  }

  public PersistedDecisionRequirements copy() {
    final var copy = new PersistedDecisionRequirements();
    copy.decisionRequirementsId.set(BufferUtil.cloneBuffer(getDecisionRequirementsId()));
    copy.decisionRequirementsName.set(BufferUtil.cloneBuffer(getDecisionRequirementsName()));
    copy.decisionRequirementsVersion.set(getDecisionRequirementsVersion());
    copy.decisionRequirementsKey.set(getDecisionRequirementsKey());
    copy.resourceName.set(BufferUtil.cloneBuffer(getResourceName()));
    copy.checksum.set(BufferUtil.cloneBuffer(getChecksum()));
    copy.resource.set(BufferUtil.cloneBuffer(getResource()));
    copy.tenantId = BufferUtil.wrapString(getTenantId());
    copy.deploymentKey = getDeploymentKey();
    return copy;
  }

  public DirectBuffer getDecisionRequirementsId() {
    return decisionRequirementsId.get();
  }

  public DirectBuffer getDecisionRequirementsName() {
    return decisionRequirementsName.get();
  }

  public int getDecisionRequirementsVersion() {
    return decisionRequirementsVersion.get();
  }

  public long getDecisionRequirementsKey() {
    return decisionRequirementsKey.get();
  }

  public DirectBuffer getResourceName() {
    return resourceName.get();
  }

  public DirectBuffer getChecksum() {
    return checksum.get();
  }

  public DirectBuffer getResource() {
    return resource.get();
  }

  public String getTenantId() {
    return bufferAsString(tenantId);
  }

  public void setTenantId(final String tenantId) {
    this.tenantId = BufferUtil.wrapString(tenantId);
  }

  public long getDeploymentKey() {
    return deploymentKey;
  }

  public void setDeploymentKey(final long deploymentKey) {
    this.deploymentKey = deploymentKey;
  }

  @Override
  protected MsgpackCodec<PersistedDecisionRequirements> codec() {
    return PersistedDecisionRequirementsCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedDecisionRequirements> ops() {
    return PersistedDecisionRequirementsOps.INSTANCE;
  }
}
