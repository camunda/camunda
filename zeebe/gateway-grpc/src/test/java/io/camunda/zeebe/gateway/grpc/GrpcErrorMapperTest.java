/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.gateway.grpc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import com.fasterxml.jackson.core.JsonParseException;
import com.google.protobuf.InvalidProtocolBufferException;
import com.google.rpc.Status;
import io.atomix.cluster.messaging.MessagingException.ConnectionClosed;
import io.camunda.zeebe.broker.client.api.BrokerErrorException;
import io.camunda.zeebe.broker.client.api.BrokerRejectionException;
import io.camunda.zeebe.broker.client.api.PartitionInRecoveryException;
import io.camunda.zeebe.broker.client.api.RequestRetriesExhaustedException;
import io.camunda.zeebe.broker.client.api.dto.BrokerError;
import io.camunda.zeebe.broker.client.api.dto.BrokerRejection;
import io.camunda.zeebe.protocol.impl.encoding.MsgPackConverter;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.test.util.logging.RecordingAppender;
import io.grpc.Status.Code;
import io.grpc.StatusRuntimeException;
import io.grpc.protobuf.StatusProto;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.stream.IntStream;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.slf4j.Log4jLogger;
import org.apache.logging.slf4j.Log4jMarkerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.helpers.NOPLogger;

final class GrpcErrorMapperTest {
  private final RecordingAppender recorder = new RecordingAppender();
  private GrpcErrorMapper errorMapper;

  private Logger log;
  private Log4jLogger logger;

  @BeforeEach
  void beforeEach() {
    log = (Logger) LogManager.getLogger(UUID.randomUUID().toString());
    logger = new Log4jLogger(new Log4jMarkerFactory(), log, log.getName());
    errorMapper = new GrpcErrorMapper(logger);

    recorder.start();
    log.addAppender(recorder);
  }

  @AfterEach
  void tearDown() {
    recorder.stop();
    log.removeAppender(recorder);
  }

  @Test
  void shouldLogResourceExhaustedErrorOnTrace() {
    // given
    final var brokerError = new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "Resources exhausted");
    final BrokerErrorException exception = new BrokerErrorException(brokerError);

    // when
    log.setLevel(Level.TRACE);
    final StatusRuntimeException statusException = errorMapper.mapError(exception);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.RESOURCE_EXHAUSTED);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    final LogEvent event = recorder.getAppendedEvents().get(0);
    assertThat(event.getLevel()).isEqualTo(Level.TRACE);
  }

  @Test
  void shouldReturnUnavailableOnPartitionInRecovery() {
    // given
    final var exception = new PartitionInRecoveryException(1);

    // when
    log.setLevel(Level.TRACE);
    final StatusRuntimeException statusException = errorMapper.mapError(exception);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(statusException.getStatus().getDescription()).contains("recovery mode");
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    final LogEvent event = recorder.getAppendedEvents().getFirst();
    assertThat(event.getLevel()).isEqualTo(Level.TRACE);
  }

  @Test
  void shouldAddDetailsForPartitionInRecoveryException() throws InvalidProtocolBufferException {
    // given - the request was rejected by other partitions before a recovering one was found
    final var exception = new PartitionInRecoveryException(3);
    final var detailException =
        new BrokerErrorException(new BrokerError(ErrorCode.RESOURCE_EXHAUSTED, "backpressure"));
    final Status expectedDetail =
        StatusProto.fromThrowable(
            new GrpcErrorMapper(NOPLogger.NOP_LOGGER).mapError(detailException));
    exception.addSuppressed(detailException);

    // when
    final Status status = StatusProto.fromThrowable(errorMapper.mapError(exception));

    // then
    assertThat(status.getCode()).isEqualTo(Code.UNAVAILABLE.value());
    assertThat(status.getDetailsCount()).isEqualTo(1);
    final Status statusDetail = status.getDetails(0).unpack(Status.class);
    assertThat(statusDetail.getCode()).isEqualTo(expectedDetail.getCode());
    assertThat(statusDetail.getMessage()).isEqualTo(expectedDetail.getMessage());
  }

  @Test
  void shouldAddDetailsForRequestRetriesExhaustedException() throws InvalidProtocolBufferException {
    // given
    final var exception = new RequestRetriesExhaustedException();
    final BrokerError brokerError =
        new BrokerError(ErrorCode.PARTITION_LEADER_MISMATCH, "Wrong partition");
    final BrokerErrorException detailException = new BrokerErrorException(brokerError);
    final Status expectedDetail =
        StatusProto.fromThrowable(
            new GrpcErrorMapper(NOPLogger.NOP_LOGGER).mapError(detailException));

    // when
    exception.addSuppressed(detailException);
    log.setLevel(Level.TRACE);
    final StatusRuntimeException statusException = errorMapper.mapError(exception);
    final Status status = StatusProto.fromThrowable(statusException);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.RESOURCE_EXHAUSTED);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    assertThat(recorder.getAppendedEvents().get(0).getLevel())
        .isEqualTo(Level.TRACE); // resource exhausted
    assertThat(status.getDetailsCount()).isEqualTo(1);

    final Status statusDetail = status.getDetails(0).unpack(Status.class);
    assertThat(statusDetail.getCode()).isEqualTo(expectedDetail.getCode());
    assertThat(statusDetail.getMessage()).isEqualTo(expectedDetail.getMessage());
  }

  @Test
  void shouldLogTimeoutExceptionOnDebugWithoutStacktrace() {
    // given
    final ExecutionException executionException =
        new ExecutionException(new TimeoutException("Timed out after 1s"));

    // when
    log.setLevel(Level.TRACE);
    final StatusRuntimeException statusException = errorMapper.mapError(executionException);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.DEADLINE_EXCEEDED);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    final LogEvent event = recorder.getAppendedEvents().get(0);
    assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
    assertThat(event.getMessage().getFormattedMessage()).contains("Timed out after 1s");
    assertThat(event.getThrown()).isNull();
  }

  @Test
  void shouldThrottleTimeoutLogsButStillMapEveryTimeout() {
    // given
    log.setLevel(Level.DEBUG);

    // when
    final var statuses =
        IntStream.range(0, 100)
            .mapToObj(
                i ->
                    errorMapper
                        .mapError(new ExecutionException(new TimeoutException("t" + i)))
                        .getStatus()
                        .getCode())
            .toList();

    // then
    assertThat(statuses).hasSize(100).containsOnly(Code.DEADLINE_EXCEEDED);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
  }

  @Test
  void shouldNotLogSuppressedTimeoutsNorUseUpTheTimeoutThrottle() {
    // given
    final var retriesExhausted = new RequestRetriesExhaustedException();
    retriesExhausted.addSuppressed(new TimeoutException("suppressed timeout"));
    log.setLevel(Level.DEBUG);

    // when
    errorMapper.mapError(retriesExhausted);
    errorMapper.mapError(new ExecutionException(new TimeoutException("top level timeout")));

    // then
    assertThat(recorder.getAppendedEvents())
        .singleElement()
        .satisfies(
            event ->
                assertThat(event.getMessage().getFormattedMessage()).contains("top level timeout"));
  }

  @Test
  void shouldLogJsonParseExceptionOnDebug() {
    // given
    try {
      MsgPackConverter.convertToMsgPack("{\"json\":\"invalid\"");
      fail("Expected to throw exception");
    } catch (final RuntimeException runtimeException) {
      assertThat(runtimeException.getCause()).isInstanceOf(JsonParseException.class);
      final JsonParseException exception = (JsonParseException) runtimeException.getCause();

      // when
      log.setLevel(Level.DEBUG);
      final StatusRuntimeException statusException = errorMapper.mapError(exception);

      // then
      assertThat(statusException.getStatus().getCode()).isEqualTo(Code.INVALID_ARGUMENT);
      assertThat(recorder.getAppendedEvents()).hasSize(1);
      final LogEvent event = recorder.getAppendedEvents().get(0);
      assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
    }
  }

  @Test
  void shouldLogIllegalArgumentExceptionOnDebugWithBigIntTooLong() {
    // given
    try {
      MsgPackConverter.convertToMsgPack("{\"mybigintistoolong\":123456789012345678901234567890}");
      fail("Expected to throw exception");
    } catch (final RuntimeException runtimeException) {
      assertThat(runtimeException.getCause()).isInstanceOf(IllegalArgumentException.class);
      final IllegalArgumentException exception =
          (IllegalArgumentException) runtimeException.getCause();

      // when
      log.setLevel(Level.DEBUG);
      final StatusRuntimeException statusException = errorMapper.mapError(exception);

      // then
      assertThat(statusException.getStatus().getCode()).isEqualTo(Code.INVALID_ARGUMENT);
      assertThat(recorder.getAppendedEvents()).hasSize(1);
      final LogEvent event = recorder.getAppendedEvents().get(0);
      assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
    }
  }

  @Test
  void shouldReturnAbortedOnConnectionClosed() {
    // given
    final var error = new ConnectionClosed("Closed");

    // when
    log.setLevel(Level.DEBUG);
    final StatusRuntimeException statusException = errorMapper.mapError(error);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.ABORTED);
  }

  @Test
  void shouldLogPartitionUnavailableErrorOnDebug() {
    // given
    final var brokerError =
        new BrokerError(ErrorCode.PARTITION_UNAVAILABLE, "Partition unavailable");
    final BrokerErrorException exception = new BrokerErrorException(brokerError);

    // when
    log.setLevel(Level.DEBUG);
    final StatusRuntimeException statusException = errorMapper.mapError(exception);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.UNAVAILABLE);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    final LogEvent event = recorder.getAppendedEvents().getFirst();
    assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
  }

  @Test
  void shouldLogMaxMessageSizeExceededErrorOnDebug() {
    // given
    final var brokerError =
        new BrokerError(ErrorCode.MALFORMED_REQUEST, "Max message size exceeded");
    final BrokerErrorException exception = new BrokerErrorException(brokerError);

    // when
    log.setLevel(Level.DEBUG);
    final StatusRuntimeException statusException = errorMapper.mapError(exception);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.INVALID_ARGUMENT);
    assertThat(recorder.getAppendedEvents()).hasSize(1);
    final LogEvent event = recorder.getAppendedEvents().getFirst();
    assertThat(event.getLevel()).isEqualTo(Level.DEBUG);
  }

  @Test
  void shouldMapAlreadyExistsRejectionToAlreadyExistsStatus() {
    // given
    final var reason =
        "Expected to create instance of process with business id 'order-12345', but an instance with this business id already exists for process definition 'bpmnProcessId'";
    final var rejection =
        new BrokerRejection(
            ProcessInstanceCreationIntent.CREATE, 1L, RejectionType.ALREADY_EXISTS, reason);
    final var exception = new BrokerRejectionException(rejection);

    // when
    final StatusRuntimeException statusException = errorMapper.mapError(exception);

    // then
    assertThat(statusException.getStatus().getCode()).isEqualTo(Code.ALREADY_EXISTS);
    assertThat(statusException.getStatus().getDescription())
        .isEqualTo("Command 'CREATE' rejected with code 'ALREADY_EXISTS': " + reason);
  }
}
