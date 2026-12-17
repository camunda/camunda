/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.message;

import io.camunda.zeebe.db.DbValue;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class MessageSubscription extends MsgpackBufferValue<MessageSubscription>
    implements DbValue {

  final MessageSubscriptionRecord record = new MessageSubscriptionRecord();
  final RequiredLong key = new RequiredLong();
  boolean correlating = false;
  final UnknownProperties unknownProperties = new UnknownProperties();

  public MessageSubscriptionRecord getRecord() {
    return record;
  }

  public MessageSubscription setRecord(final MessageSubscriptionRecord record) {
    this.record.wrap(record);
    return this;
  }

  public long getKey() {
    return key.get();
  }

  public MessageSubscription setKey(final long key) {
    this.key.set(key);
    return this;
  }

  public boolean isCorrelating() {
    return correlating;
  }

  public MessageSubscription setCorrelating(final boolean correlating) {
    this.correlating = correlating;
    return this;
  }

  // The nested record reads its values from the input buffer, so the input is copied first.
  @Override
  protected MsgpackCodec<MessageSubscription> codec() {
    return MessageSubscriptionCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<MessageSubscription> ops() {
    return MessageSubscriptionOps.INSTANCE;
  }
}
