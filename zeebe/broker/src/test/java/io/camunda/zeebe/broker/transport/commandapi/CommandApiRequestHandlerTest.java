/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.commandapi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import io.camunda.cluster.PartitionId;
import io.camunda.cluster.PhysicalTenantIds;
import io.camunda.zeebe.broker.test.TestPublishMessageRequest;
import io.camunda.zeebe.logstreams.impl.LogStreamMetrics;
import io.camunda.zeebe.logstreams.impl.flowcontrol.FlowControl;
import io.camunda.zeebe.logstreams.impl.flowcontrol.FlowControl.Rejection;
import io.camunda.zeebe.logstreams.impl.flowcontrol.RateLimit;
import io.camunda.zeebe.logstreams.impl.flowcontrol.StabilizingAIMDLimit;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.LogStreamWriter.WriteFailure;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.encoding.ErrorResponse;
import io.camunda.zeebe.protocol.impl.encoding.ExecuteCommandRequest;
import io.camunda.zeebe.protocol.impl.encoding.ExecuteCommandResponse;
import io.camunda.zeebe.protocol.impl.encoding.ExecuteQueryRequest;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.ProcessInstanceCreationIntent;
import io.camunda.zeebe.scheduler.Actor;
import io.camunda.zeebe.scheduler.ActorScheduler;
import io.camunda.zeebe.scheduler.testing.ControlledActorSchedulerExtension;
import io.camunda.zeebe.transport.ServerOutput;
import io.camunda.zeebe.util.Either;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.BufferWriter;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.agrona.DirectBuffer;
import org.agrona.ExpandableArrayBuffer;
import org.agrona.concurrent.UnsafeBuffer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

public class CommandApiRequestHandlerTest {
  @RegisterExtension
  final ControlledActorSchedulerExtension scheduler = new ControlledActorSchedulerExtension();

  final CommandApiRequestHandler handler =
      new CommandApiRequestHandler(
          new PartitionId(PhysicalTenantIds.DEFAULT_PHYSICAL_TENANT_ID, 0));
  private LogStreamWriter logStreamWriter;

  @BeforeEach
  public void setup() {
    scheduler.submitActor(handler);
    logStreamWriter = mock(LogStreamWriter.class);
    handler.addPartition(0, logStreamWriter);
    scheduler.workUntilDone();
  }

  @Test
  public void shouldRejectCommandWithInvalidTemplate() {
    // given
    final var request = new ExecuteQueryRequest();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.INVALID_MESSAGE_TEMPLATE);
  }

  @Test
  public void shouldRejectCommandIfNotLeader() {
    // given
    final var request = new ExecuteCommandRequest();
    handler.removePartition(0);
    scheduler.workUntilDone();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
  }

  @Test
  public void shouldRejectCommandWithoutEvent() {
    // given
    final var request = new ExecuteCommandRequest();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.UNSUPPORTED_MESSAGE);
  }

  @Test
  public void shouldRejectCommandWithUnknownEvent() {
    // given
    final var request = new ExecuteCommandRequest();
    request.setValueType(ValueType.ERROR);

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.UNSUPPORTED_MESSAGE);
  }

  @Test
  public void shouldWriteToLog() {
    // given
    final var logWriter = mock(LogStreamWriter.class);
    when(logWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(true);
    handler.addPartition(0, logWriter);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    handleRequest(request);

    // then
    verify(logWriter).tryWrite(any(WriteContext.class), any(LogAppendEntry.class));
  }

  @Test
  public void shouldReturnProcessingPausedIfPartitionPaused() {
    // given
    final var logWriter = mock(LogStreamWriter.class);
    when(logWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(true);
    when(logWriter.tryWrite(any(WriteContext.class), any(LogAppendEntry.class)))
        .thenReturn(Either.left(WriteFailure.WRITE_LIMIT_EXHAUSTED));
    handler.addPartition(0, logWriter);
    handler.onRecovered(0);
    handler.onPaused(0);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofSeconds(5))
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorData)
        .extracting(errorData -> BufferUtil.bufferAsString(errorData))
        .isEqualTo("Processing paused for partition '0'");
  }

  @Test
  public void shouldReturnPartitionLeaderMismatchWhileFrozenForTransfer() {
    // given
    handler.addPartition(0, mock(LogStreamWriter.class));
    handler.onRecovered(0);
    handler.onTransferFreeze(true);
    handler.onPaused(0);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofSeconds(5))
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
  }

  @Test
  public void shouldReturnPartitionLeaderMismatchWhenNoLongerLeaderWhilePaused() {
    // given
    handler.addPartition(0, mock(LogStreamWriter.class));
    handler.onRecovered(0);
    handler.onPaused(0);
    handler.removePartition(0);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofSeconds(5))
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
  }

  @Test
  public void shouldWriteToLogWhenLeadingAgainAfterTransfer() {
    // given
    handler.onTransferFreeze(true);
    handler.removePartition(0);
    final var logWriter = mock(LogStreamWriter.class);
    when(logWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(true);
    handler.addPartition(0, logWriter);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    handleRequest(request);

    // then
    verify(logWriter).tryWrite(any(WriteContext.class), any(LogAppendEntry.class));
  }

  @Test
  public void shouldReturnPartitionLeaderMismatchWhenWriterClosed() {
    // given
    final var logWriter = mock(LogStreamWriter.class);
    when(logWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(true);
    when(logWriter.tryWrite(any(WriteContext.class), any(LogAppendEntry.class)))
        .thenReturn(Either.left(WriteFailure.CLOSED));
    handler.addPartition(0, logWriter);
    scheduler.workUntilDone();

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode)
        .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
  }

  @Test
  public void shouldRejectRequestIfTooLarge() {
    when(logStreamWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(false);

    final var request =
        new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
    request.serializeValue();

    // when
    final var responseFuture = handleRequest(request);

    // then
    assertThat(responseFuture)
        .succeedsWithin(Duration.ofMinutes(1))
        .matches(Either::isLeft)
        .extracting(Either::getLeft)
        .extracting(ErrorResponse::getErrorCode, e -> BufferUtil.bufferAsString(e.getErrorData()))
        .containsExactly(
            ErrorCode.MALFORMED_REQUEST, "Request size is above configured maxMessageSize.");
  }

  private CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>> handleRequest(
      final BufferWriter request) {
    final var future = sendRequest(handler, request);
    scheduler.workUntilDone();
    return future;
  }

  private CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>> sendRequest(
      final CommandApiRequestHandler target, final BufferWriter request) {
    return sendRequest(target, encodeRequest(request), request.getLength());
  }

  private CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>> sendRequest(
      final CommandApiRequestHandler target, final DirectBuffer request, final int length) {
    final var future = new CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>>();
    target.onRequest(createServerOutput(future), 0, 0, request, 0, length);
    return future;
  }

  private static UnsafeBuffer encodeRequest(final BufferWriter request) {
    final var buffer = new UnsafeBuffer(new byte[request.getLength()]);
    request.write(buffer, 0);
    return buffer;
  }

  private ServerOutput createServerOutput(
      final CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>> future) {
    return serverResponse -> {
      final var buffer = new ExpandableArrayBuffer();
      serverResponse.write(buffer, 0);

      final var error = new ErrorResponse();
      if (error.tryWrap(buffer)) {
        error.wrap(buffer, 0, serverResponse.getLength());
        future.complete(Either.left(error));
        return;
      }

      final var response = new ExecuteCommandResponse();
      try {
        response.wrap(buffer, 0, serverResponse.getLength());
        future.complete(Either.right(response));
      } catch (final Exception e) {
        future.completeExceptionally(e);
      }
    };
  }

  @Nested
  class CpuBudgetExhaustedTest {
    private ActorScheduler exhausted;
    private ActorScheduler neighbour;

    @BeforeEach
    void startSchedulers() {
      exhausted = newSingleCpuThreadScheduler();
      neighbour = newSingleCpuThreadScheduler();
      exhausted.cpuBudgetGate().setExhausted(true);
    }

    @AfterEach
    void stopSchedulers() throws Exception {
      try (final var ignoredExhausted = exhausted;
          final var ignoredNeighbour = neighbour) {
        // closed by try-with-resources
      }
    }

    @Test
    void shouldRejectWithoutDecodingOrWritingWhenTheTenantsBudgetIsExhausted() {
      // given
      final var exhaustedHandler = submitHandler(exhausted, "exhausted");
      final var neighbourHandler = submitHandler(neighbour, "neighbour");
      final var exhaustedWriter = mock(LogStreamWriter.class);
      final var neighbourWriter = mock(LogStreamWriter.class);
      when(neighbourWriter.canWriteEvents(anyInt(), anyInt())).thenReturn(true);
      when(neighbourWriter.tryWrite(any(WriteContext.class), any(LogAppendEntry.class)))
          .thenReturn(Either.right(1L));
      exhaustedHandler.addPartition(0, exhaustedWriter);
      neighbourHandler.addPartition(0, neighbourWriter);
      final var request = publishMessageRequest();
      final var exhaustedRequest = spy(encodeRequest(request));

      // when
      final var rejected = sendRequest(exhaustedHandler, exhaustedRequest, request.getLength());
      sendRequest(neighbourHandler, request);

      // then
      assertThat(awaitError(rejected).getErrorCode()).isEqualTo(ErrorCode.RESOURCE_EXHAUSTED);
      verify(neighbourWriter, timeout(5000))
          .tryWrite(any(WriteContext.class), any(LogAppendEntry.class));
      verifyNoInteractions(exhaustedRequest, exhaustedWriter);
    }

    @Test
    void shouldReturnLeaderMismatchWithoutDecodingWhenNotLeader() {
      // given
      final var exhaustedHandler = submitHandler(exhausted, "exhausted");
      final var request = publishMessageRequest();
      final var spiedRequest = spy(encodeRequest(request));

      // when
      final var rejected = sendRequest(exhaustedHandler, spiedRequest, request.getLength());

      // then
      assertThat(awaitError(rejected).getErrorCode())
          .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
      verifyNoInteractions(spiedRequest);
    }

    @Test
    void shouldReturnLeaderMismatchWithoutDecodingWhenFrozenForTransfer() {
      // given
      final var exhaustedHandler = submitHandler(exhausted, "exhausted");
      final var exhaustedWriter = mock(LogStreamWriter.class);
      exhaustedHandler.addPartition(0, exhaustedWriter);
      exhaustedHandler.onTransferFreeze(true);
      final var request = publishMessageRequest();
      final var spiedRequest = spy(encodeRequest(request));

      // when
      final var rejected = sendRequest(exhaustedHandler, spiedRequest, request.getLength());

      // then
      assertThat(awaitError(rejected).getErrorCode())
          .isEqualTo(ErrorCode.PARTITION_LEADER_MISMATCH);
      verifyNoInteractions(spiedRequest, exhaustedWriter);
    }

    @Test
    void shouldReturnOutOfDiskSpaceWithoutDecodingWhenOutOfDiskSpace() {
      // given
      final var exhaustedHandler = submitHandler(exhausted, "exhausted");
      final var exhaustedWriter = mock(LogStreamWriter.class);
      exhaustedHandler.addPartition(0, exhaustedWriter);
      exhaustedHandler.onDiskSpaceNotAvailable();
      final var request = publishMessageRequest();
      final var spiedRequest = spy(encodeRequest(request));

      // when
      final var rejected = sendRequest(exhaustedHandler, spiedRequest, request.getLength());

      // then
      final var error = awaitError(rejected);
      assertThat(error.getErrorCode()).isEqualTo(ErrorCode.RESOURCE_EXHAUSTED);
      assertThat(BufferUtil.bufferAsString(error.getErrorData())).contains("out of disk space");
      verifyNoInteractions(spiedRequest, exhaustedWriter);
    }

    @Test
    void shouldExhaustOnlyPausedTenantsRequestLimitUntilBudgetRefills() {
      // given
      final var command = WriteContext.userCommand(ProcessInstanceCreationIntent.CREATE);
      final var pausedPartition = newFlowControlWithOneInFlight(command);
      final var neighbourPartition = newFlowControlWithOneInFlight(command);

      // when - the paused tenant cannot drain its in-flight command while the neighbour does
      final var pausedProcessed = scheduleOnProcessed(exhausted, pausedPartition);
      final var neighbourProcessed = scheduleOnProcessed(neighbour, neighbourPartition);

      // then - only the paused partition's in-flight request limit stays exhausted
      assertThat(neighbourProcessed).succeedsWithin(Duration.ofSeconds(5));
      assertThat(neighbourPartition.tryAcquire(command, List.of()).isRight()).isTrue();
      assertThat(pausedPartition.tryAcquire(command, List.of()).getLeft())
          .isEqualTo(Rejection.RequestLimitExhausted);
      assertThat(pausedProcessed).isNotDone();

      // when - the paused tenant's budget refills
      exhausted.cpuBudgetGate().setExhausted(false);

      // then - its processor runs and releases the in-flight request limit
      assertThat(pausedProcessed).succeedsWithin(Duration.ofSeconds(5));
      assertThat(pausedPartition.tryAcquire(command, List.of()).isRight()).isTrue();
    }

    private ActorScheduler newSingleCpuThreadScheduler() {
      final var actorScheduler =
          ActorScheduler.newActorScheduler()
              .setCpuBoundActorThreadCount(1)
              .setIoBoundActorThreadCount(0)
              .build();
      actorScheduler.start();
      return actorScheduler;
    }

    private CommandApiRequestHandler submitHandler(
        final ActorScheduler actorScheduler, final String tenant) {
      final var requestHandler = new CommandApiRequestHandler(new PartitionId(tenant, 0));
      actorScheduler.submitActor(requestHandler).join();
      return requestHandler;
    }

    private TestPublishMessageRequest publishMessageRequest() {
      final var request =
          new TestPublishMessageRequest("test", "1").setMessageId("1").setTimeToLive(0);
      request.serializeValue();
      return request;
    }

    private ErrorResponse awaitError(
        final CompletableFuture<Either<ErrorResponse, ExecuteCommandResponse>> responseFuture) {
      assertThat(responseFuture).succeedsWithin(Duration.ofSeconds(5)).matches(Either::isLeft);
      return responseFuture.join().getLeft();
    }

    private FlowControl newFlowControlWithOneInFlight(final WriteContext command) {
      final var flowControl =
          new FlowControl(
              mock(LogStreamMetrics.class),
              StabilizingAIMDLimit.newBuilder().initialLimit(1).minLimit(1).maxLimit(1).build(),
              RateLimit.disabled(),
              2);
      flowControl.registerEntry(1L, flowControl.tryAcquire(command, List.of()).get());
      return flowControl;
    }

    private CompletableFuture<Void> scheduleOnProcessed(
        final ActorScheduler actorScheduler, final FlowControl flowControl) {
      final var processed = new CompletableFuture<Void>();
      actorScheduler.submitActor(
          new Actor() {
            @Override
            protected void onActorStarted() {
              flowControl.onProcessed(1L);
              processed.complete(null);
            }
          });
      return processed;
    }
  }
}
