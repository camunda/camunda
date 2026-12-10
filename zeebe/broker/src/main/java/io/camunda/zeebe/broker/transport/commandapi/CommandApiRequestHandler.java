/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.transport.commandapi;

import io.camunda.cluster.PartitionId;
import io.camunda.zeebe.broker.Loggers;
import io.camunda.zeebe.broker.transport.AsyncApiRequestHandler;
import io.camunda.zeebe.broker.transport.ErrorResponseWriter;
import io.camunda.zeebe.logstreams.log.LogAppendEntry;
import io.camunda.zeebe.logstreams.log.LogStreamWriter;
import io.camunda.zeebe.logstreams.log.WriteContext;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.impl.record.UnifiedRecordValue;
import io.camunda.zeebe.protocol.record.ErrorCode;
import io.camunda.zeebe.protocol.record.ExecuteCommandRequestDecoder;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.ValueTypes;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.scheduler.future.ActorFuture;
import io.camunda.zeebe.scheduler.future.CompletableActorFuture;
import io.camunda.zeebe.util.Either;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;

@NullMarked
final class CommandApiRequestHandler
    extends AsyncApiRequestHandler<CommandApiRequestReader, CommandApiResponseWriter> {
  private static final Logger LOG = Loggers.TRANSPORT_LOGGER;
  private static final String[] SUPPORTED_VALUE_TYPES =
      ValueTypes.userCommands().map(Enum::name).toArray(String[]::new);

  private @Nullable LogStreamWriter leadingStream;
  private boolean isDiskSpaceAvailable = true;
  private boolean processingPaused;
  private boolean frozenForTransfer;

  CommandApiRequestHandler(final PartitionId partitionId) {
    super("CommandApi", partitionId, CommandApiRequestReader::new, CommandApiResponseWriter::new);
  }

  @Override
  protected boolean pausesWhenCpuBudgetExhausted() {
    // keeps running to reject new commands while the CPU budget is exhausted
    return false;
  }

  @Override
  protected boolean checkRequestAdmission(
      final int partitionId, final ErrorResponseWriter errorWriter) {
    if (!actor.isCpuBudgetExhausted()) {
      return true;
    }
    getWritableStream(partitionId, errorWriter, true);
    return false;
  }

  @Override
  protected ActorFuture<Either<ErrorResponseWriter, CommandApiResponseWriter>> handleAsync(
      final int partitionId,
      final long requestId,
      final CommandApiRequestReader requestReader,
      final CommandApiResponseWriter responseWriter,
      final ErrorResponseWriter errorWriter) {
    return CompletableActorFuture.completed(
        handle(partitionId, requestId, requestReader, responseWriter, errorWriter));
  }

  public void onRecovered(final int partitionId) {
    actor.run(() -> processingPaused = false);
  }

  public void onPaused(final int partitionId) {
    actor.run(() -> processingPaused = true);
  }

  public void onResumed(final int partitionId) {
    actor.run(() -> processingPaused = false);
  }

  private Either<ErrorResponseWriter, CommandApiResponseWriter> handle(
      final int partitionId,
      final long requestId,
      final CommandApiRequestReader requestReader,
      final CommandApiResponseWriter responseWriter,
      final ErrorResponseWriter errorWriter) {
    return handleExecuteCommandRequest(
        partitionId, requestId, requestReader, responseWriter, errorWriter);
  }

  private Either<ErrorResponseWriter, CommandApiResponseWriter> handleExecuteCommandRequest(
      final int partitionId,
      final long requestId,
      final CommandApiRequestReader reader,
      final CommandApiResponseWriter responseWriter,
      final ErrorResponseWriter errorWriter) {

    final var logStreamWriter =
        getWritableStream(partitionId, errorWriter, actor.isCpuBudgetExhausted());
    if (logStreamWriter == null) {
      return Either.left(errorWriter);
    }

    if (processingPaused) {
      return Either.left(
          errorWriter.partitionUnavailable(
              String.format("Processing paused for partition '%s'", partitionId)));
    }

    final var command = reader.getMessageDecoder();

    final var valueType = command.valueType();
    final var intent = Intent.fromProtocolValue(valueType, command.intent());
    final var value = reader.value();
    final long operationReference = command.operationReference();
    final var metadata = reader.metadata();

    metadata.requestId(requestId);
    metadata.requestStreamId(partitionId);
    metadata.recordType(RecordType.COMMAND);
    metadata.intent(intent);
    metadata.valueType(valueType);
    metadata.operationReference(operationReference);

    if (value == null) {
      errorWriter.unsupportedMessage(valueType.name(), SUPPORTED_VALUE_TYPES);
      return Either.left(errorWriter);
    }

    try {
      return writeCommand(command.key(), metadata, value, logStreamWriter, errorWriter, partitionId)
          .map(b -> responseWriter)
          .mapLeft(failure -> errorWriter);

    } catch (final Exception error) {
      final String errorMessage =
          "Failed to write client request to partition '%d', %s".formatted(partitionId, error);
      LOG.error(errorMessage);
      return Either.left(errorWriter.internalError(errorMessage));
    }
  }

  private @Nullable LogStreamWriter getWritableStream(
      final int partitionId, final ErrorResponseWriter errorWriter, final boolean budgetExhausted) {
    if (!isDiskSpaceAvailable) {
      errorWriter.outOfDiskSpace(partitionId);
      return null;
    }

    final var logStreamWriter = leadingStream;
    // the gateway retries a leader mismatch against the next leader; other errors reach the client
    if (logStreamWriter == null || frozenForTransfer) {
      errorWriter.partitionLeaderMismatch(partitionId);
      return null;
    }

    if (budgetExhausted) {
      errorWriter.resourceExhausted(
          "CPU budget exhausted for partition '%d'.".formatted(partitionId));
      return null;
    }
    return logStreamWriter;
  }

  private Either<ErrorResponseWriter, Boolean> writeCommand(
      final long key,
      final RecordMetadata metadata,
      final UnifiedRecordValue value,
      final LogStreamWriter logStreamWriter,
      final ErrorResponseWriter errorWriter,
      final int partitionId) {
    final LogAppendEntry appendEntry;
    if (key != ExecuteCommandRequestDecoder.keyNullValue()) {
      appendEntry = LogAppendEntry.of(key, metadata, value);
    } else {
      appendEntry = LogAppendEntry.of(metadata, value);
    }

    if (logStreamWriter.canWriteEvents(1, appendEntry.getLength())) {
      return logStreamWriter
          .tryWrite(WriteContext.userCommand(metadata.getIntent()), appendEntry)
          .map(ignore -> true)
          .mapLeft(error -> errorWriter.mapWriteError(partitionId, error));
    } else {
      return Either.left(
          errorWriter
              .errorCode(ErrorCode.MALFORMED_REQUEST)
              .errorMessage("Request size is above configured maxMessageSize."));
    }
  }

  void addPartition(final int partitionId, final LogStreamWriter logStreamWriter) {
    actor.submit(
        () -> {
          leadingStream = logStreamWriter;
          frozenForTransfer = false;
        });
  }

  void onTransferFreeze(final boolean frozen) {
    actor.submit(() -> frozenForTransfer = frozen);
  }

  void removePartition(final int partitionId) {
    actor.submit(() -> leadingStream = null);
  }

  void onDiskSpaceNotAvailable() {
    actor.submit(
        () -> {
          isDiskSpaceAvailable = false;
          LOG.debug("Broker is out of disk space. All client requests will be rejected");
        });
  }

  void onDiskSpaceAvailable() {
    actor.submit(() -> isDiskSpaceAvailable = true);
  }
}
