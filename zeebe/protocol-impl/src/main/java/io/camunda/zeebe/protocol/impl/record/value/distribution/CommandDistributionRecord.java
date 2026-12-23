/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.protocol.impl.record.value.distribution;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.camunda.zeebe.msgpack.pojo.*;
import io.camunda.zeebe.msgpack.value.ValueArray;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.EmbeddedRecordValues;
import io.camunda.zeebe.protocol.impl.record.MsgpackRecordValue;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.protocol.record.value.CommandDistributionRecordValue;
import io.camunda.zeebe.util.buffer.BufferUtil;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;

@MsgpackObject
public final class CommandDistributionRecord extends MsgpackBufferValue<CommandDistributionRecord>
    implements MsgpackRecordValue, CommandDistributionRecordValue {
  private static final EnumSet<ValueType> DISTRIBUTABLE_TYPES =
      EnumSet.of(
          ValueType.DEPLOYMENT,
          ValueType.PROCESS,
          ValueType.MESSAGE_SUBSCRIPTION,
          ValueType.RESOURCE_DELETION,
          ValueType.SIGNAL,
          ValueType.USER,
          ValueType.CLOCK,
          ValueType.AUTHORIZATION,
          ValueType.ROLE,
          ValueType.TENANT,
          ValueType.MAPPING_RULE,
          ValueType.POLICY_UPDATE,
          ValueType.PROCESS_DEFINITION_SUSPENSION,
          ValueType.GROUP,
          ValueType.SCALE,
          ValueType.IDENTITY_SETUP,
          ValueType.BATCH_OPERATION_CREATION,
          ValueType.BATCH_OPERATION_LIFECYCLE_MANAGEMENT,
          ValueType.BATCH_OPERATION_PARTITION_LIFECYCLE,
          ValueType.CLUSTER_VARIABLE,
          ValueType.GLOBAL_LISTENER_BATCH,
          ValueType.GLOBAL_LISTENER,
          ValueType.COMMAND_DISTRIBUTION);
  private static final DirectBuffer EMPTY_AUTH_INFO = BufferUtil.createCopy(AuthInfo.EMPTY);

  final RequiredInt partitionId = new RequiredInt();
  DirectBuffer queueId = Decoding.EMPTY;
  ValueType valueType = ValueType.NULL_VAL;
  int intent = Intent.NULL_VAL;

  @Raw(map = true)
  DirectBuffer commandValue = EmbeddedRecordValues.EMPTY_MAP;

  @Raw(map = true)
  DirectBuffer authInfo = EMPTY_AUTH_INFO;

  long startTime = -1L;

  // Only set on STARTED; persisted in COMMAND_DISTRIBUTION_HOOKS; not exported.
  final List<CommandDistributionHook> hooks = new ArrayList<>();
  // On COMPLETE_PARTITION the record key is the key of the completion command's own distribution.
  long distributionKey = -1L;
  boolean completionDeferred;
  DirectBuffer referenceKey = Decoding.EMPTY;
  final UnknownProperties unknownProperties = new UnknownProperties();

  public CommandDistributionRecord wrap(final CommandDistributionRecord other) {
    setPartitionId(other.getPartitionId())
        .setQueueId(other.getQueueId())
        .setValueType(other.getValueType())
        .setIntent(other.getIntent())
        .setCommandValue(other.getCommandValue())
        .setAuthInfo(other.getAuthInfo());
    return this;
  }

  @Override
  public int getPartitionId() {
    return partitionId.get();
  }

  @Override
  public String getQueueId() {
    final var value = BufferUtil.bufferAsString(queueId);
    return value.isEmpty() ? null : value;
  }

  @Override
  public ValueType getValueType() {
    return valueType;
  }

  @Override
  public Intent getIntent() {
    return toIntent(getValueType(), intent);
  }

  /** Reads the stored intent value back into the intent of the given value type. */
  static Intent toIntent(final ValueType valueType, final int intentValue) {
    if (intentValue < 0 || intentValue > Short.MAX_VALUE) {
      throw new IllegalStateException(
          String.format(
              "Expected to read the intent, but it's persisted value '%d' is not a short integer",
              intentValue));
    }
    return Intent.fromProtocolValue(valueType, (short) intentValue);
  }

  @Override
  public @Nullable MsgpackRecordValue getCommandValue() {
    return decodeCommand(valueType, commandValue);
  }

  static @Nullable MsgpackRecordValue decodeCommand(
      final ValueType type, final DirectBuffer bytes) {
    if (type != ValueType.NULL_VAL
        && !EmbeddedRecordValues.EMPTY_MAP.equals(bytes)
        && !DISTRIBUTABLE_TYPES.contains(type)) {
      throw new IllegalStateException("Unsupported distributed command type: " + type);
    }
    return EmbeddedRecordValues.decode(type, bytes);
  }

  /** Snapshots the command and its type. A null command clears both. */
  public CommandDistributionRecord setCommandValue(
      final @Nullable MsgpackRecordValue commandValue) {
    this.commandValue = EmbeddedRecordValues.encode(commandValue);
    valueType = MsgpackRecordValue.valueTypeOf(commandValue, valueType);
    return this;
  }

  public CommandDistributionRecord setIntent(final Intent intent) {
    this.intent = intent.value();
    return this;
  }

  public CommandDistributionRecord setValueType(final ValueType valueType) {
    this.valueType = valueType;
    return this;
  }

  public CommandDistributionRecord setQueueId(final String queueId) {
    this.queueId = queueId == null ? Decoding.EMPTY : BufferUtil.wrapString(queueId);
    return this;
  }

  public CommandDistributionRecord setPartitionId(final int partitionId) {
    this.partitionId.set(partitionId);
    return this;
  }

  public long getStartTime() {
    return startTime;
  }

  public CommandDistributionRecord setStartTime(final long startTimeProperty) {
    this.startTime = startTimeProperty;
    return this;
  }

  /**
   * @return the hooks of this distribution
   */
  @JsonIgnore
  public ValueArray<CommandDistributionHook> getHooks() {
    return ValueArray.wrap(hooks, CommandDistributionHook::new);
  }

  /**
   * Adds a copy of the given hook, a command to write once the distribution reaches the hook's
   * trigger.
   */
  public CommandDistributionRecord addHook(final CommandDistributionHook hook) {
    getHooks().add().copyFrom(hook);
    return this;
  }

  @Override
  public long getDistributionKey() {
    return distributionKey;
  }

  public CommandDistributionRecord setDistributionKey(final long distributionKey) {
    this.distributionKey = distributionKey;
    return this;
  }

  @Override
  public boolean isCompletionDeferred() {
    return completionDeferred;
  }

  public CommandDistributionRecord setCompletionDeferred(final boolean completionDeferred) {
    this.completionDeferred = completionDeferred;
    return this;
  }

  @Override
  public String getReferenceKey() {
    return BufferUtil.bufferAsString(referenceKey);
  }

  public CommandDistributionRecord setReferenceKey(final String referenceKey) {
    this.referenceKey = BufferUtil.wrapString(referenceKey);
    return this;
  }

  @JsonIgnoreProperties
  public AuthInfo getAuthInfo() {
    return AuthInfo.decode(authInfo, 0, authInfo.capacity());
  }

  public CommandDistributionRecord setAuthInfo(final AuthInfo authInfo) {
    this.authInfo = BufferUtil.createCopy(authInfo);
    return this;
  }

  @Override
  protected MsgpackCodec<CommandDistributionRecord> codec() {
    return CommandDistributionRecordCodec.INSTANCE;
  }

  @Override
  protected MsgpackOps<CommandDistributionRecord> ops() {
    return CommandDistributionRecordOps.INSTANCE;
  }
}
