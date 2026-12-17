/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.agentinstance;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.agentinstance.AgentInstanceRecord;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class DbAgentInstance extends MsgpackBufferValue<DbAgentInstance> implements DbValue {

  final AgentInstanceRecord agentInstance = new AgentInstanceRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public AgentInstanceRecord getRecord() {
    return agentInstance;
  }

  public void setRecord(final AgentInstanceRecord record) {
    agentInstance.copyFrom(record);
  }

  @Override
  protected MsgpackCodec<DbAgentInstance> codec() {
    return DbAgentInstanceCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<DbAgentInstance> ops() {
    return DbAgentInstanceOps.INSTANCE;
  }
}
