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
import io.camunda.zeebe.protocol.impl.record.value.message.MessageStartEventSubscriptionRecord;
import org.jspecify.annotations.NullMarked;

@MsgpackObject
@NullMarked
public final class MessageStartEventSubscription
    extends MsgpackBufferValue<MessageStartEventSubscription> implements DbValue {

  @Key("messageStartEventSubscriptionRecord")
  final MessageStartEventSubscriptionRecord record = new MessageStartEventSubscriptionRecord();

  final RequiredLong key = new RequiredLong();
  final UnknownProperties unknownProperties = new UnknownProperties();

  public MessageStartEventSubscriptionRecord getRecord() {
    return record;
  }

  public void setRecord(final MessageStartEventSubscriptionRecord record) {
    this.record.wrap(record);
  }

  public long getKey() {
    return key.get();
  }

  public MessageStartEventSubscription setKey(final long key) {
    this.key.set(key);
    return this;
  }

  // The nested record reads its values from the input buffer, so the input is copied first.
  @Override
  protected MsgpackCodec<MessageStartEventSubscription> codec() {
    return MessageStartEventSubscriptionCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<MessageStartEventSubscription> ops() {
    return MessageStartEventSubscriptionOps.INSTANCE;
  }
}
