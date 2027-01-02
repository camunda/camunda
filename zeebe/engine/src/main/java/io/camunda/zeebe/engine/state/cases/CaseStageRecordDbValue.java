/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.cases;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import org.jspecify.annotations.NullMarked;

/** The stored form of a case stage: wraps the case stage record. */
@MsgpackObject
@NullMarked
public final class CaseStageRecordDbValue extends MsgpackBufferValue<CaseStageRecordDbValue>
    implements DbValue {

  final CaseStageRecord caseStageRecord = new CaseStageRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public CaseStageRecord getRecord() {
    return caseStageRecord;
  }

  public CaseStageRecordDbValue setRecord(final CaseStageRecord record) {
    caseStageRecord.copyFrom(record);
    return this;
  }

  @Override
  protected MsgpackCodec<CaseStageRecordDbValue> codec() {
    return CaseStageRecordDbValueCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CaseStageRecordDbValue> ops() {
    return CaseStageRecordDbValueOps.INSTANCE;
  }
}
