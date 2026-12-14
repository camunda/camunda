/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.stream.api;

import io.camunda.zeebe.msgpack.UnpackedObject;
import io.camunda.zeebe.protocol.impl.record.RecordMetadata;
import io.camunda.zeebe.protocol.record.RecordType;
import io.camunda.zeebe.protocol.record.RecordValue;
import io.camunda.zeebe.protocol.record.RejectionType;
import io.camunda.zeebe.protocol.record.ValueType;
import io.camunda.zeebe.protocol.record.intent.Intent;
import io.camunda.zeebe.stream.api.records.ExceededBatchRecordSizeException;
import io.camunda.zeebe.util.Either;

/** Builder to compose the processing result */
public interface ProcessingResultBuilder extends ProcessingSession {

  /**
   * Appends a record to the result
   *
   * @return returns itself for method chaining
   * @throws ExceededBatchRecordSizeException if the appended record doesn't fit into the
   *     RecordBatch
   */
  default ProcessingResultBuilder appendRecord(
      final long key, final RecordValue value, final RecordMetadata metadata)
      throws RuntimeException {
    final var either = appendRecordReturnEither(key, value, metadata);

    if (either.isLeft()) {
      // This is how we handled too big record batches as well, except that this is now a
      // different place. Before an exception was raised during the writing, now it is during
      // processing. Both will lead to the onError call, such that the RecordProcessors can handle
      // this case.
      throw either.getLeft();
    }
    return either.get();
  }

  /**
   * Appends a record to the result, returns an {@link Either<RuntimeException,
   * ProcessingResultBuilder>} which indicates whether the appending was successful or not. This is
   * useful in case were potentially we could reach the record batch limit size. The return either
   * allows to handle such error case gracefully.
   *
   * @return returns either a failure or itself for chaining
   */
  Either<RuntimeException, ProcessingResultBuilder> appendRecordReturnEither(
      final long key, final RecordValue value, final RecordMetadata metadata);

  /**
   * Appends a command as if it came from outside the current processing batch: unlike other
   * follow-up records, it inherits no metadata from the batch's initial command (e.g. operation or
   * batch operation reference, authorization), and it is written to the log unprocessed, so it is
   * processed later in a batch of its own. Records it produces in turn inherit only its metadata.
   *
   * <p>Use it to write back a command that was produced earlier and kept aside, so that it is
   * processed exactly as it would have been without the detour.
   *
   * @return returns itself for method chaining
   * @throws ExceededBatchRecordSizeException if the appended record doesn't fit into the
   *     RecordBatch
   */
  default ProcessingResultBuilder appendIsolatedCommand(
      final long key, final RecordValue value, final RecordMetadata metadata) {
    return appendRecord(key, value, metadata);
  }

  /**
   * Sets the response for the result; will be overwritten if called more than once
   *
   * @return returns itself for method chaining
   */
  default ProcessingResultBuilder withResponse(
      final RecordType type,
      final long key,
      final Intent intent,
      final UnpackedObject value,
      final ValueType valueType,
      final RejectionType rejectionType,
      final String rejectionReason,
      final long requestId,
      final int requestStreamId) {
    return withResponse(
        type,
        key,
        intent,
        value,
        valueType,
        rejectionType,
        rejectionReason,
        requestId,
        requestStreamId,
        "");
  }

  /**
   * Sets the response for the result; will be overwritten if called more than once
   *
   * @param receiverId the ID of the cluster member that received the request, or an empty string if
   *     it's this member or isn't known
   * @return returns itself for method chaining
   */
  ProcessingResultBuilder withResponse(
      final RecordType type,
      final long key,
      final Intent intent,
      final UnpackedObject value,
      final ValueType valueType,
      final RejectionType rejectionType,
      final String rejectionReason,
      final long requestId,
      final int requestStreamId,
      final String receiverId);

  /**
   * Appends a task to be executed after a successful commit ProcessingResultBuilder (replacement
   * for side effects)
   *
   * @return returns itself for method chaining
   */
  ProcessingResultBuilder appendPostCommitTask(PostCommitTask task);

  /**
   * Resets itself with the post commit tasks reset
   *
   * @return itself for method chaining
   */
  ProcessingResultBuilder resetPostCommitTasks();

  /**
   * Signals that any follow-up commands generated during the processing of the current record
   * should be scheduled for handling in a new, separate command batch, rather than being processed
   * within the current batch.
   *
   * <p>This method is typically called when a processor (see {@code
   * TypedRecordProcessor#shouldProcessResultsInSeparateBatches()}) has requested isolation for the
   * results it produces. Separating follow-up commands into distinct batches can improve
   * consistency and error isolation (e.g., a failure in one follow-up will not impact the
   * processing of others). However, it may also lead to reduced throughput due to increased
   * overhead, though it enables interleaving with user or system commands at batch boundaries.
   *
   * @return this builder instance for chaining
   */
  default ProcessingResultBuilder withProcessInASeparateBatch() {
    return this;
  }

  ProcessingResult build();

  boolean canWriteEventOfLength(int eventLength);
}
