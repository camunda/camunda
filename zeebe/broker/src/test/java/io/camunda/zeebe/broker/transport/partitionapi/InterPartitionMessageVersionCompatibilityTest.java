/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.partitionapi;

import static io.camunda.zeebe.broker.transport.partitionapi.InterPartitionCommandSenderImpl.LEGACY_TOPIC_PREFIX;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

import io.atomix.cluster.MemberId;
import io.atomix.cluster.messaging.ClusterCommunicationService;
import io.camunda.zeebe.broker.protocol.InterPartitionMessageDecoder;
import io.camunda.zeebe.broker.protocol.InterPartitionMessageEncoder;
import io.camunda.zeebe.broker.protocol.MessageHeaderDecoder;
import io.camunda.zeebe.broker.protocol.MessageHeaderEncoder;
import io.camunda.zeebe.broker.transport.backupapi.CheckpointSnapshotReserver;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.encoding.AuthInfo;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.value.message.MessageSubscriptionRecord;
import io.camunda.zeebe.protocol.record.RecordMetadataDecoder;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.MessageSubscriptionIntent;
import io.camunda.zeebe.scheduler.testing.TestConcurrencyControl;
import io.camunda.zeebe.util.Either;
import java.util.Map;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;

/**
 * Schema version 6 of {@code InterPartitionMessage} appends {@code operationReference} to the fixed
 * block. During a rolling update, brokers of version 5 and 6 exchange these messages, so both
 * directions must keep decoding.
 */
final class InterPartitionMessageVersionCompatibilityTest {

  private static final int PREVIOUS_VERSION = 5;
  private static final int PREVIOUS_BLOCK_LENGTH =
      InterPartitionMessageEncoder.operationReferenceEncodingOffset();

  @Test
  void shouldAppendOperationReferenceAsLastFixedField() {
    // then - only a trailing field keeps every previous field at its old offset
    assertThat(InterPartitionMessageEncoder.SCHEMA_VERSION).isEqualTo(PREVIOUS_VERSION + 1);
    assertThat(
            PREVIOUS_BLOCK_LENGTH + InterPartitionMessageEncoder.operationReferenceEncodingLength())
        .isEqualTo(InterPartitionMessageEncoder.BLOCK_LENGTH);
  }

  @Test
  void shouldReceiveMessageFromPreviousVersionSender() {
    // given - a message laid out like a version 5 sender writes it
    final var command =
        new MessageSubscriptionRecord().setProcessInstanceKey(1).setElementInstanceKey(2);
    final var authInfo =
        AuthInfo.ofClaims(Map.of("authorized_username", "demo"))
            .withFormat(AuthInfo.AuthDataFormat.PRE_AUTHORIZED);
    final var message = encodePreviousVersionMessage(command, authInfo, 42L);
    final var logStreamWriter = logStreamWriter();
    final var receiver =
        new InterPartitionCommandReceiverImpl(
            logStreamWriter, mock(CheckpointSnapshotReserver.class), new TestConcurrencyControl());

    // when
    receiver.handleMessage(new MemberId("0"), message);

    // then
    final var entryCaptor = ArgumentCaptor.forClass(LogAppendEntry.class);
    verify(logStreamWriter).tryWrite(any(WriteContext.class), entryCaptor.capture());
    final var entry = entryCaptor.getValue();
    final var metadata = readMetadata(entry);
    assertThat(entry.key()).isEqualTo(42L);
    assertThat(metadata.getValueType()).isEqualTo(ValueType.MESSAGE_SUBSCRIPTION);
    assertThat(metadata.getIntent()).isEqualTo(MessageSubscriptionIntent.CORRELATE);
    assertThat(metadata.getAuthorization()).isEqualTo(authInfo);
    assertThat(metadata.getOperationReference())
        .isEqualTo(RecordMetadataDecoder.operationReferenceNullValue());
    assertThat(((MessageSubscriptionRecord) entry.recordValue()).getElementInstanceKey())
        .isEqualTo(2L);
  }

  @Test
  void shouldBeReadableByPreviousVersionReceiver() {
    // given - a message sent by the current version with an operation reference
    final var command =
        new MessageSubscriptionRecord().setProcessInstanceKey(1).setElementInstanceKey(2);
    final var authInfo =
        AuthInfo.ofClaims(Map.of("authorized_username", "demo"))
            .withFormat(AuthInfo.AuthDataFormat.PRE_AUTHORIZED);
    final var message = sendWithCurrentVersion(command, authInfo, 42L, 123L);

    // when - decoded like a version 5 receiver: it knows only version 5 fields and locates the
    // variable-length data through the block length announced in the header
    final var buffer = new UnsafeBuffer(message);
    final var header = new MessageHeaderDecoder().wrap(buffer, 0);
    final var decoder =
        new InterPartitionMessageDecoder()
            .wrap(
                buffer,
                MessageHeaderDecoder.ENCODED_LENGTH,
                header.blockLength(),
                PREVIOUS_VERSION);

    // then - the new field is skipped and every previous field and the payload stay intact
    assertThat(header.blockLength()).isEqualTo(InterPartitionMessageEncoder.BLOCK_LENGTH);
    assertThat(decoder.recordKey()).isEqualTo(42L);
    assertThat(decoder.valueType()).isEqualTo(ValueType.MESSAGE_SUBSCRIPTION.value());
    assertThat(decoder.intent()).isEqualTo(MessageSubscriptionIntent.CORRELATE.value());
    assertThat(decoder.operationReference())
        .isEqualTo(InterPartitionMessageDecoder.operationReferenceNullValue());

    final var decodedCommand = new MessageSubscriptionRecord();
    final var commandLength = decoder.commandLength();
    decodedCommand.wrap(
        buffer,
        decoder.limit() + InterPartitionMessageDecoder.commandHeaderLength(),
        commandLength);
    decoder.skipCommand();
    assertThat(decodedCommand.getElementInstanceKey()).isEqualTo(2L);

    final var authLength = decoder.authLength();
    final var decodedAuth =
        AuthInfo.decode(
            buffer, decoder.limit() + InterPartitionMessageDecoder.authHeaderLength(), authLength);
    assertThat(decodedAuth).isEqualTo(authInfo);
  }

  private static byte[] encodePreviousVersionMessage(
      final MessageSubscriptionRecord command, final AuthInfo authInfo, final long recordKey) {
    final var commandBuffer = new UnsafeBuffer(new byte[command.getLength()]);
    command.write(commandBuffer, 0);
    final var authBuffer = new UnsafeBuffer(new byte[authInfo.getLength()]);
    authInfo.write(authBuffer, 0);

    final var buffer = new ExpandableArrayBuffer();
    new MessageHeaderEncoder()
        .wrap(buffer, 0)
        .blockLength(PREVIOUS_BLOCK_LENGTH)
        .templateId(InterPartitionMessageEncoder.TEMPLATE_ID)
        .schemaId(InterPartitionMessageEncoder.SCHEMA_ID)
        .version(PREVIOUS_VERSION);
    final var encoder =
        new InterPartitionMessageEncoder()
            .wrap(buffer, MessageHeaderEncoder.ENCODED_LENGTH)
            .receiverPartitionId(1)
            .valueType(ValueType.MESSAGE_SUBSCRIPTION.value())
            .intent(MessageSubscriptionIntent.CORRELATE.value())
            .recordKey(recordKey)
            .checkpointId(-1)
            .checkpointType(InterPartitionMessageEncoder.checkpointTypeNullValue());
    // a version 5 sender starts the variable-length data right after its shorter block
    encoder.limit(MessageHeaderEncoder.ENCODED_LENGTH + PREVIOUS_BLOCK_LENGTH);
    encoder.putCommand(commandBuffer, 0, commandBuffer.capacity());
    encoder.putAuth(authBuffer, 0, authBuffer.capacity());

    final var message = new byte[encoder.limit()];
    buffer.getBytes(0, message);
    return message;
  }

  private static byte[] sendWithCurrentVersion(
      final MessageSubscriptionRecord command,
      final AuthInfo authInfo,
      final long recordKey,
      final long operationReference) {
    final var communicationService = mock(ClusterCommunicationService.class);
    final var sender =
        new InterPartitionCommandSenderImpl(communicationService, LEGACY_TOPIC_PREFIX);
    sender.setCurrentLeader(1, MemberId.from("1"));
    sender.sendCommand(
        1,
        ValueType.MESSAGE_SUBSCRIPTION,
        MessageSubscriptionIntent.CORRELATE,
        recordKey,
        command,
        authInfo,
        operationReference);

    final var messageCaptor = ArgumentCaptor.forClass(byte[].class);
    verify(communicationService)
        .unicast(eq(LEGACY_TOPIC_PREFIX + 1), messageCaptor.capture(), any(), any(), eq(true));
    return messageCaptor.getValue();
  }

  private static LogStreamWriter logStreamWriter() {
    final var writer =
        mock(LogStreamWriter.class, withSettings().defaultAnswer(Answers.RETURNS_SELF));
    when(writer.tryWrite(any(WriteContext.class), any(LogAppendEntry.class)))
        .thenReturn(Either.right(1L));
    return writer;
  }

  private static RecordMetadata readMetadata(final LogAppendEntry entry) {
    final var writer = entry.recordMetadata();
    final var buffer = new ExpandableArrayBuffer();
    writer.write(buffer, 0);
    final var metadata = new RecordMetadata();
    metadata.wrap(buffer, 0, writer.getLength());
    return metadata;
  }
}
