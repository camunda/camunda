/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.authorization;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.authorization.RoleRecord;
import io.camunda.zeebe.util.buffer.BufferUtil;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class PersistedRole extends MsgpackBufferValue<PersistedRole> implements DbValue {

  final RequiredLong roleKey = new RequiredLong();
  final RequiredBuffer roleId = new RequiredBuffer();
  final RequiredBuffer name = new RequiredBuffer();
  final RequiredBuffer description = new RequiredBuffer();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public long getRoleKey() {
    return roleKey.get();
  }

  public PersistedRole setRoleKey(final long roleKey) {
    this.roleKey.set(roleKey);
    return this;
  }

  public String getRoleId() {
    return BufferUtil.bufferAsString(roleId.get());
  }

  public String getName() {
    return BufferUtil.bufferAsString(name.get());
  }

  public PersistedRole setName(final String name) {
    this.name.set(BufferUtil.wrapString(name));
    return this;
  }

  public String getDescription() {
    return BufferUtil.bufferAsString(description.get());
  }

  public PersistedRole setDescription(final String description) {
    this.description.set(BufferUtil.wrapString(description));
    return this;
  }

  public PersistedRole copy() {
    final var copy = new PersistedRole();
    copy.copyFrom(this);
    return copy;
  }

  /**
   * Wraps the provided RoleRecord into this PersistedRole instance. Copies the properties from the
   * RoleRecord to the corresponding properties of this persisted role, allowing the current
   * instance to reflect the state of the provided record.
   *
   * @param roleRecord the RoleRecord from which to copy the data
   */
  public void from(final RoleRecord roleRecord) {
    roleKey.set(roleRecord.getRoleKey());
    roleId.set(BufferUtil.wrapString(roleRecord.getRoleId()));
    name.set(BufferUtil.wrapString(roleRecord.getName()));
    description.set(BufferUtil.wrapString(roleRecord.getDescription()));
  }

  @Override
  protected MsgpackCodec<PersistedRole> codec() {
    return PersistedRoleCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedRole> ops() {
    return PersistedRoleOps.INSTANCE;
  }
}
