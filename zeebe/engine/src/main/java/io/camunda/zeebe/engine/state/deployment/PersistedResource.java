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
import io.camunda.zeebe.protocol.impl.record.value.deployment.ResourceRecord;
import io.camunda.zeebe.protocol.record.value.TenantOwned;
import io.camunda.zeebe.util.ProjectionOf;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class PersistedResource extends MsgpackBufferValue<PersistedResource>
    implements DbValue, ProjectionOf<ResourceRecord, PersistedResource> {
  final RequiredBuffer resourceId = new RequiredBuffer();
  final RequiredInt version = new RequiredInt();
  final RequiredLong resourceKey = new RequiredLong();

  @Binary DirectBuffer checksum = Decoding.EMPTY;

  final RequiredBuffer resourceName = new RequiredBuffer();
  DirectBuffer tenantId = BufferUtil.wrapString(TenantOwned.DEFAULT_TENANT_IDENTIFIER);
  long deploymentKey = -1L;
  DirectBuffer versionTag = Decoding.EMPTY;
  DirectBuffer resource = Decoding.EMPTY;
  final UnknownProperties unknownProperties = new UnknownProperties();

  public PersistedResource copy() {
    final var copy = new PersistedResource();
    copy.resourceId.set(BufferUtil.cloneBuffer(getResourceId()));
    copy.version.set(getVersion());
    copy.resourceKey.set(getResourceKey());
    copy.checksum = BufferUtil.cloneBuffer(getChecksum());
    copy.resourceName.set(BufferUtil.cloneBuffer(getResourceName()));
    copy.tenantId = BufferUtil.wrapString(getTenantId());
    copy.deploymentKey = getDeploymentKey();
    copy.versionTag = BufferUtil.wrapString(getVersionTag());
    copy.resource = BufferUtil.cloneBuffer(resource);
    return copy;
  }

  public DirectBuffer getResourceId() {
    return resourceId.get();
  }

  public int getVersion() {
    return version.get();
  }

  public String getVersionTag() {
    return bufferAsString(versionTag);
  }

  public long getResourceKey() {
    return resourceKey.get();
  }

  public DirectBuffer getChecksum() {
    return checksum;
  }

  public DirectBuffer getResourceName() {
    return resourceName.get();
  }

  public String getTenantId() {
    return bufferAsString(tenantId);
  }

  public long getDeploymentKey() {
    return deploymentKey;
  }

  public DirectBuffer getResourceBuffer() {
    return resource;
  }

  @Override
  public PersistedResource wrap(final ResourceRecord record) {
    resourceId.set(BufferUtil.wrapString(record.getResourceId()));
    version.set(record.getVersion());
    resourceKey.set(record.getResourceKey());
    checksum = record.getChecksumBuffer();
    resourceName.set(BufferUtil.wrapString(record.getResourceName()));
    tenantId = BufferUtil.wrapString(record.getTenantId());
    deploymentKey = record.getDeploymentKey();
    versionTag = BufferUtil.wrapString(record.getVersionTag());
    resource = record.getResourceBuffer();
    return this;
  }

  public boolean isDuplicateOf(final DirectBuffer resourceName, final DirectBuffer checksum) {
    return getResourceName().equals(resourceName) && getChecksum().equals(checksum);
  }

  @Override
  protected MsgpackCodec<PersistedResource> codec() {
    return PersistedResourceCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedResource> ops() {
    return PersistedResourceOps.INSTANCE;
  }
}
