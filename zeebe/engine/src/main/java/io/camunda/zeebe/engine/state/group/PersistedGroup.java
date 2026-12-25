/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.group;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.group.GroupRecord;
import io.camunda.zeebe.util.ProjectionOf;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class PersistedGroup extends MsgpackBufferValue<PersistedGroup>
    implements DbValue, ProjectionOf<GroupRecord, PersistedGroup> {

  final RequiredLong groupKey = new RequiredLong();
  final RequiredBuffer groupId = new RequiredBuffer();
  final RequiredBuffer description = new RequiredBuffer();
  final RequiredBuffer name = new RequiredBuffer();
  final UnknownProperties unknownProperties = new UnknownProperties();

  @Override
  public PersistedGroup wrap(final GroupRecord group) {
    groupKey.set(group.getGroupKey());
    groupId.set(BufferUtil.wrapString(group.getGroupId()));
    description.set(BufferUtil.wrapString(group.getDescription()));
    name.set(group.getNameBuffer());
    return this;
  }

  public long getGroupKey() {
    return groupKey.get();
  }

  public PersistedGroup setGroupKey(final long groupKey) {
    this.groupKey.set(groupKey);
    return this;
  }

  public String getGroupId() {
    return BufferUtil.bufferAsString(groupId.get());
  }

  public PersistedGroup setGroupId(final String groupId) {
    this.groupId.set(BufferUtil.wrapString(groupId));
    return this;
  }

  public String getDescription() {
    return BufferUtil.bufferAsString(description.get());
  }

  public PersistedGroup setDescription(final String description) {
    this.description.set(BufferUtil.wrapString(description));
    return this;
  }

  public String getName() {
    return BufferUtil.bufferAsString(name.get());
  }

  public PersistedGroup setName(final String name) {
    this.name.set(BufferUtil.wrapString(name));
    return this;
  }

  @Override
  protected MsgpackCodec<PersistedGroup> codec() {
    return PersistedGroupCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedGroup> ops() {
    return PersistedGroupOps.INSTANCE;
  }
}
