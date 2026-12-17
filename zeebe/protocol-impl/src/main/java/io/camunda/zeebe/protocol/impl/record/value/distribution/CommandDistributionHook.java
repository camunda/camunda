/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.distribution;

import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.spec.MsgPackReader;
import io.camunda.zeebe.msgpack.spec.MsgPackWriter;
import io.camunda.zeebe.msgpack.value.StringValue;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import org.agrona.concurrent.UnsafeBuffer;

/**
 * A command that the distributing partition writes once a command distribution reached the point
 * given by the hook's {@link Trigger}.
 */
public final class CommandDistributionHook extends UnpackedObject {

  private static final StringValue TRIGGER_KEY = new StringValue("trigger");
  private static final StringValue VALUE_TYPE_KEY = new StringValue("valueType");
  private static final StringValue INTENT_KEY = new StringValue("intent");
  private static final StringValue COMMAND_VALUE_KEY = new StringValue("commandValue");

  private final EnumProperty<Trigger> triggerProperty =
      new EnumProperty<>(TRIGGER_KEY, Trigger.class);
  private final EnumProperty<ValueType> valueTypeProperty =
      new EnumProperty<>(VALUE_TYPE_KEY, ValueType.class, ValueType.NULL_VAL);
  private final IntegerProperty intentProperty = new IntegerProperty(INTENT_KEY, Intent.NULL_VAL);
  private final ObjectProperty<UnifiedRecordValue> commandValueProperty =
      new ObjectProperty<>(COMMAND_VALUE_KEY, new UnifiedRecordValue(10));
  private final MsgPackWriter commandValueWriter = new MsgPackWriter();
  private final MsgPackReader commandValueReader = new MsgPackReader();

  public CommandDistributionHook() {
    super(4);
    declareProperty(triggerProperty)
        .declareProperty(valueTypeProperty)
        .declareProperty(intentProperty)
        .declareProperty(commandValueProperty);
  }

  public Trigger getTrigger() {
    return triggerProperty.getValue();
  }

  public ValueType getValueType() {
    return valueTypeProperty.getValue();
  }

  public Intent getIntent() {
    return CommandDistributionRecord.toIntent(getValueType(), intentProperty.getValue());
  }

  /**
   * @return the command value as a concrete instance of the record value of its value type
   */
  public MsgpackRecordValue getCommandValue() {
    return CommandDistributionRecord.toConcreteCommandValue(
        getValueType(), commandValueProperty.getValue(), commandValueWriter);
  }

  public CommandDistributionHook setTrigger(final Trigger trigger) {
    triggerProperty.setValue(trigger);
    return this;
  }

  /** Sets the command that the hook triggers, its value type follows from the value. */
  public CommandDistributionHook setCommand(
      final Intent intent, final MsgpackRecordValue commandValue) {
    valueTypeProperty.setValue(commandValue.valueType());
    intentProperty.setValue(intent.value());
    final var valueBuffer = new UnsafeBuffer(0, 0);
    final int encodedLength = commandValue.getLength();
    valueBuffer.wrap(new byte[encodedLength]);
    commandValue.write(valueBuffer, 0);
    commandValueProperty
        .getValue()
        .read(commandValueReader.wrap(valueBuffer, 0, encodedLength));
    return this;
  }

  /** The point of a command distribution at which the distributing partition writes the hook. */
  public enum Trigger {
    /** All partitions acknowledged the distributed command, i.e. the distribution finished. */
    ALL_ACKNOWLEDGED,
    /** All partitions completed the work of the distributed command, i.e. after COMPLETED. */
    ALL_COMPLETED
  }
}
