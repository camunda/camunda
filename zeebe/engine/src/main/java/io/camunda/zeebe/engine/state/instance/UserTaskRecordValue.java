/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.usertask.UserTaskRecord;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class UserTaskRecordValue extends MsgpackBufferValue<UserTaskRecordValue>
    implements DbValue {

  final UserTaskRecord userTaskRecord = new UserTaskRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public UserTaskRecord getRecord() {
    return userTaskRecord;
  }

  public void setRecordWithoutVariables(final UserTaskRecord record) {
    userTaskRecord.wrapWithoutVariables(record);
  }

  public void setRecord(final UserTaskRecord record) {
    userTaskRecord.wrap(record);
  }

  @Override
  protected MsgpackCodec<UserTaskRecordValue> codec() {
    return UserTaskRecordValueCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<UserTaskRecordValue> ops() {
    return UserTaskRecordValueOps.INSTANCE;
  }
}
