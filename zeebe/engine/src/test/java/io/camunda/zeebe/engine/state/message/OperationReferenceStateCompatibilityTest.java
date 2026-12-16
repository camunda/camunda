/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.engine.state.message;

import static org.assertj.core.api.Assertions.assertThat;

import io.camunda.zeebe.engine.state.distribution.PersistedCommandDistribution;
import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.msgpack.property.EnumProperty;
import io.camunda.zeebe.msgpack.property.IntegerProperty;
import io.camunda.zeebe.msgpack.property.LongProperty;
import io.camunda.zeebe.msgpack.property.ObjectProperty;
import io.camunda.zeebe.msgpack.property.StringProperty;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfoProperty;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import java.util.Map;
import org.agrona.DirectBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;

/**
 * Snapshots written by the previous version contain {@link RequestData} and {@link
 * PersistedCommandDistribution} entries without the operation reference. After an update they must
 * decode to the same state, with the operation reference unset.
 */
final class OperationReferenceStateCompatibilityTest {

  @Test
  void shouldReadRequestDataPersistedByPreviousVersion() {
    // given
    final var previous = new PreviousRequestData();
    previous.requestId.setValue(123L);
    previous.requestStreamId.setValue(7);

    // when
    final var requestData = new RequestData();
    requestData.wrap(write(previous), 0, previous.getLength());

    // then
    assertThat(requestData.getRequestId()).isEqualTo(123L);
    assertThat(requestData.getRequestStreamId()).isEqualTo(7);
    assertThat(requestData.getOperationReference())
        .isEqualTo(RecordMetadataDecoder.operationReferenceNullValue());
  }

  @Test
  void shouldReadCommandDistributionPersistedByPreviousVersion() {
    // given
    final var authInfo =
        AuthInfo.ofClaims(Map.of("authorized_username", "demo"))
            .withFormat(AuthInfo.AuthDataFormat.PRE_AUTHORIZED);
    final var command =
        new MessageSubscriptionRecord().setProcessInstanceKey(4L).setElementInstanceKey(5L);
    final var previous = new PreviousPersistedCommandDistribution();
    previous.queueId.setValue("queue");
    previous.valueType.setValue(ValueType.MESSAGE_SUBSCRIPTION);
    previous.intent.setValue(MessageSubscriptionIntent.CORRELATE.value());
    previous.commandValue.getValue().copyFrom(command);
    previous.authInfo.setValue(authInfo);

    // when
    final var distribution = new PersistedCommandDistribution();
    distribution.wrap(write(previous), 0, previous.getLength());

    // then
    assertThat(distribution.getQueueId()).contains("queue");
    assertThat(distribution.getValueType()).isEqualTo(ValueType.MESSAGE_SUBSCRIPTION);
    assertThat(distribution.getIntent()).isEqualTo(MessageSubscriptionIntent.CORRELATE);
    assertThat(distribution.getAuthInfo()).isEqualTo(authInfo);
    final var decodedCommand = new MessageSubscriptionRecord();
    decodedCommand.copyFrom(distribution.getCommandValue());
    assertThat(decodedCommand.getElementInstanceKey()).isEqualTo(5L);
    assertThat(distribution.getOperationReference())
        .isEqualTo(RecordMetadataDecoder.operationReferenceNullValue());
  }

  private static DirectBuffer write(final UnpackedObject value) {
    final var buffer = new UnsafeBuffer(new byte[value.getLength()]);
    value.write(buffer, 0);
    return buffer;
  }

  /** The layout of {@link RequestData} before the operation reference was added. */
  private static final class PreviousRequestData extends UnpackedObject {
    private final LongProperty requestId = new LongProperty("requestId");
    private final IntegerProperty requestStreamId = new IntegerProperty("requestStreamId");

    private PreviousRequestData() {
      super(2);
      declareProperty(requestId).declareProperty(requestStreamId);
    }
  }

  /**
   * The layout of {@link PersistedCommandDistribution} before the operation reference was added.
   */
  private static final class PreviousPersistedCommandDistribution extends UnpackedObject {
    private final StringProperty queueId = new StringProperty("queueId", "");
    private final EnumProperty<ValueType> valueType =
        new EnumProperty<>("valueType", ValueType.class);
    private final IntegerProperty intent = new IntegerProperty("intent");
    private final ObjectProperty<UnifiedRecordValue> commandValue =
        new ObjectProperty<>("commandValue", new UnifiedRecordValue(10));
    private final AuthInfoProperty authInfo = new AuthInfoProperty("authInfo");

    private PreviousPersistedCommandDistribution() {
      super(5);
      declareProperty(queueId)
          .declareProperty(valueType)
          .declareProperty(intent)
          .declareProperty(commandValue)
          .declareProperty(authInfo);
    }
  }
}
