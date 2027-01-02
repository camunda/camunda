/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.hub;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEvent;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventStatus;
import io.camunda.zeebe.engine.state.immutable.HubEventState.HubEventType;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.Objects;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/** A Hub event that partition 1 received. */
@MsgpackObject
@NullMarked
public final class PersistedHubEvent extends MsgpackBufferValue<PersistedHubEvent>
    implements DbValue {

  long seqNo = 0;
  HubEventType type = HubEventType.POLICY_UPDATE;
  HubEventStatus status = HubEventStatus.BUFFERING;
  DirectBuffer reason = Decoding.EMPTY;
  final UnknownProperties unknownProperties = new UnknownProperties();

  public long getSeqNo() {
    return seqNo;
  }

  public HubEventType getType() {
    return Objects.requireNonNull(type);
  }

  public HubEventStatus getStatus() {
    return Objects.requireNonNull(status);
  }

  /** Why the event was rejected, ran into an error or was canceled; {@code null} otherwise. */
  public @Nullable String getReason() {
    final var reasonString = BufferUtil.bufferAsString(reason);
    return reasonString.isEmpty() ? null : reasonString;
  }

  public HubEvent toHubEvent() {
    return new HubEvent(getSeqNo(), getType(), getStatus(), getReason());
  }

  public PersistedHubEvent set(
      final long seqNo,
      final HubEventType type,
      final HubEventStatus status,
      final @Nullable String reason) {
    this.seqNo = seqNo;
    this.type = type;
    this.status = status;
    this.reason = BufferUtil.wrapString(reason == null ? "" : reason);
    return this;
  }

  @Override
  protected MsgpackCodec<PersistedHubEvent> codec() {
    return PersistedHubEventCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<PersistedHubEvent> ops() {
    return PersistedHubEventOps.INSTANCE;
  }
}
