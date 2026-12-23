/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.distribution;

import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.protocol.impl.encoding.EmbeddedRecordValues;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

/**
 * A command that the distributing partition writes once a command distribution reached the point
 * given by the hook's {@link Trigger}.
 */
@MsgpackObject
public final class CommandDistributionHook extends MsgpackBufferValue<CommandDistributionHook> {
  @Nullable Trigger trigger;
  ValueType valueType = ValueType.NULL_VAL;
  int intent = Intent.NULL_VAL;

  @Raw(map = true)
  DirectBuffer commandValue = EmbeddedRecordValues.EMPTY_MAP;

  final UnknownProperties unknownProperties = new UnknownProperties();

  public Trigger getTrigger() {
    return java.util.Objects.requireNonNull(trigger);
  }

  public ValueType getValueType() {
    return valueType;
  }

  public Intent getIntent() {
    return CommandDistributionRecord.toIntent(getValueType(), intent);
  }

  /**
   * @return the command value as a concrete instance of the record value of its value type
   */
  public MsgpackRecordValue getCommandValue() {
    return CommandDistributionRecord.decodeCommand(valueType, commandValue);
  }

  public CommandDistributionHook setTrigger(final Trigger trigger) {
    this.trigger = trigger;
    return this;
  }

  /** Sets the command that the hook triggers, its value type follows from the value. */
  public CommandDistributionHook setCommand(
      final Intent intent, final MsgpackRecordValue commandValue) {
    this.valueType = commandValue.valueType();
    this.intent = intent.value();
    this.commandValue = EmbeddedRecordValues.encode(commandValue);
    return this;
  }

  /** The point of a command distribution at which the distributing partition writes the hook. */
  public enum Trigger {
    /** All partitions acknowledged the distributed command, i.e. the distribution finished. */
    ALL_ACKNOWLEDGED,
    /** All partitions completed the work of the distributed command, i.e. after COMPLETED. */
    ALL_COMPLETED
  }

  @Override
  protected MsgpackCodec<CommandDistributionHook> codec() {
    return CommandDistributionHookCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CommandDistributionHook> ops() {
    return CommandDistributionHookOps.INSTANCE;
  }
}
