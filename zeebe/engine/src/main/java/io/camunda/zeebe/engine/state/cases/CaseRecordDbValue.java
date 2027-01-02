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
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseRecord;
import org.jspecify.annotations.NullMarked;

/** The stored form of a case: wraps the case record. */
@MsgpackObject
@NullMarked
public final class CaseRecordDbValue extends MsgpackBufferValue<CaseRecordDbValue>
    implements DbValue {

  final CaseRecord caseRecord = new CaseRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public CaseRecord getRecord() {
    return caseRecord;
  }

  public CaseRecordDbValue setRecord(final CaseRecord record) {
    caseRecord.copyFrom(record);
    return this;
  }

  @Override
  protected MsgpackCodec<CaseRecordDbValue> codec() {
    return CaseRecordDbValueCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CaseRecordDbValue> ops() {
    return CaseRecordDbValueOps.INSTANCE;
  }
}
