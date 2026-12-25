/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.cases;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.protocol.impl.record.value.cases.CaseStageRecord;
import org.jspecify.annotations.NullMarked;

/** The stored form of a case stage: wraps the case stage record. */
@NullMarked
public final class CaseStageRecordDbValue extends UnpackedObject implements DbValue {

  private final ObjectProperty<CaseStageRecord> recordProp =
      new ObjectProperty<>("caseStageRecord", new CaseStageRecord());

  public CaseStageRecordDbValue() {
    super(1);
    declareProperty(recordProp);
  }

  public CaseStageRecord getRecord() {
    return recordProp.getValue();
  }

  public CaseStageRecordDbValue setRecord(final CaseStageRecord record) {
    recordProp.getValue().copyFrom(record);
    return this;
  }
}
