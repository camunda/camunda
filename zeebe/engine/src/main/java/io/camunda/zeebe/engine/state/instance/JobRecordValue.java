/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.instance;

import io.camunda.zeebe.db.CopyableDbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.job.JobRecord;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class JobRecordValue extends MsgpackBufferValue<JobRecordValue>
    implements CopyableDbValue<JobRecordValue> {

  final JobRecord jobRecord = new JobRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public JobRecord getRecord() {
    return jobRecord;
  }

  public void setRecordWithoutVariables(final JobRecord record) {
    jobRecord.wrapWithoutVariables(record);
  }

  @Override
  public JobRecordValue copy() {
    final var copy = new JobRecordValue();
    copy.copyFrom(this);
    return copy;
  }

  @Override
  protected MsgpackCodec<JobRecordValue> codec() {
    return JobRecordValueCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<JobRecordValue> ops() {
    return JobRecordValueOps.INSTANCE;
  }
}
