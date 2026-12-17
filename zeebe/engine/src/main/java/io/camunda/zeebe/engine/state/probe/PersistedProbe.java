/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.probe;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.engine.state.immutable.ProbeState.State;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.probe.ProbeRecord;
import java.util.Objects;
import org.jspecify.annotations.NullMarked;

/** A probe in the state: its record and its lifecycle state. */
@MsgpackObject
@NullMarked
public final class PersistedProbe extends MsgpackBufferValue<PersistedProbe> implements DbValue {

  State state = State.ACTIVATABLE;
  final ProbeRecord record = new ProbeRecord();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public State getState() {
    return Objects.requireNonNull(state);
  }

  public PersistedProbe setState(final State state) {
    this.state = state;
    return this;
  }

  public ProbeRecord getRecord() {
    return record;
  }

  public PersistedProbe setRecord(final ProbeRecord record) {
    this.record.copyFrom(record);
    return this;
  }

  @Override
  protected MsgpackCodec<PersistedProbe> codec() {
    return PersistedProbeCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedProbe> ops() {
    return PersistedProbeOps.INSTANCE;
  }
}
