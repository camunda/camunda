/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.exporter.tasks.batchoperations;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.tuple;

import io.camunda.exporter.tasks.batchoperations.BatchOperationUpdateRepository.DocumentUpdate;
import io.camunda.exporter.tasks.batchoperations.BatchOperationUpdateRepository.NotFinishedBatchOperation;
import io.camunda.exporter.tasks.batchoperations.BatchOperationUpdateRepository.OperationsAggData;
import io.camunda.exporter.tasks.util.BulkRequestTooLargeException;
import io.camunda.webapps.schema.entities.operation.BatchOperationEntity.BatchOperationState;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class BatchOperationUpdateTaskTest {
  private static final Logger LOGGER = LoggerFactory.getLogger(BatchOperationUpdateTaskTest.class);
  private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(5);
  private static final int BATCH_SIZE = 100;
  private static final String INDEX = "test-batch-operation";
  private final TestRepository repository = Mockito.spy(new TestRepository());
  private final BatchOperationUpdateTask task =
      new BatchOperationUpdateTask(repository, BATCH_SIZE, LOGGER, Runnable::run);

  @Test
  void shouldReturnZeroIfNoBatchOperationsFound() {
    // given - when
    final var result = task.execute();

    // then
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(0);
  }

  @Test
  void shouldUpdateCompletedBatchOperationWithoutItemsWithZeroCounts() {
    // given a completed batch operation whose item query matched nothing, so it has no items and no
    // single operations
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.COMPLETED, 0));

    // when
    final var result = task.execute();

    // then it is still updated, which is what sets its end date
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(1);
    assertThat(repository.documentUpdates)
        .containsExactly(new DocumentUpdate("1", INDEX, 0L, 0L, 0L, 0L));
  }

  @ParameterizedTest
  @EnumSource(
      value = BatchOperationState.class,
      names = {"PARTIALLY_COMPLETED", "FAILED"})
  void shouldUpdatePartiallyCompletedOrFailedBatchOperationWithoutItemsWithZeroCounts(
      final BatchOperationState state) {
    // given a terminal batch operation that has no items, for example because every partition
    // failed to run the query
    repository.batchOperations.add(new NotFinishedBatchOperation("1", INDEX, state, 0));

    // when
    final var result = task.execute();

    // then it is updated like a completed one, which is what sets its end date
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(1);
    assertThat(repository.documentUpdates)
        .containsExactly(new DocumentUpdate("1", INDEX, 0L, 0L, 0L, 0L));
  }

  @ParameterizedTest
  @EnumSource(
      value = BatchOperationState.class,
      names = {"CREATED", "ACTIVE", "SUSPENDED"})
  void shouldNotUpdateNonTerminalBatchOperationWithoutItems(final BatchOperationState state) {
    // given a batch operation that has not finished, so its empty total is not final
    repository.batchOperations.add(new NotFinishedBatchOperation("1", INDEX, state, 0));

    // when
    final var result = task.execute();

    // then no zeroed update is written, as it could not set an end date anyway
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(0);
    assertThat(repository.documentUpdates).isEmpty();
  }

  @Test
  void shouldNotUpdateRunningBatchOperationWithoutSingleOperations() {
    // given a running batch operation whose single operations are not exported yet
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));

    // when
    final var result = task.execute();

    // then no zeroed update is written, as it could not set an end date anyway
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(0);
    assertThat(repository.documentUpdates).isEmpty();
  }

  @Test
  void shouldNotUpdateBatchOperationWithItemsButNoSingleOperationsLeft() {
    // given a completed batch operation that had items, but whose single operations left the
    // operation index, for example because they were archived
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.COMPLETED, 5));

    // when
    final var result = task.execute();

    // then its previously written counts are left untouched instead of being zeroed
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(0);
    assertThat(repository.documentUpdates).isEmpty();
  }

  @Test
  void shouldUpdateBatchOperations() {
    // given - when
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("2", INDEX, BatchOperationState.ACTIVE, 6));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("3", INDEX, BatchOperationState.COMPLETED, 0));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("4", INDEX, BatchOperationState.ACTIVE, 7));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    repository.finishedOperationsCount.add(new OperationsAggData("2", Map.of("COMPLETED", 6L)));
    final var result = task.execute();

    // then batch operations with single operations and those completed without items are updated,
    // while the one whose counts are simply unknown is skipped
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(3);
    assertThat(repository.documentUpdates)
        .containsExactlyInAnyOrder(
            new DocumentUpdate("1", INDEX, 5L, 0L, 5L, 5L),
            new DocumentUpdate("2", INDEX, 6L, 0L, 6L, 6L),
            new DocumentUpdate("3", INDEX, 0L, 0L, 0L, 0L));
  }

  @Test
  void shouldUpdateEachBatchOperationInTheIndexItWasFoundIn() {
    // given - batch operations read from the main index and from ordinal indices, covering both
    // an update from counted single operations and a finalization without any
    final var mainIndex = "test-batch-operation_";
    final var ordinalIndex = "test-batch-operation_ord01001";
    final var otherOrdinalIndex = "test-batch-operation_ord01002";
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", mainIndex, BatchOperationState.ACTIVE, 5));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("2", ordinalIndex, BatchOperationState.ACTIVE, 6));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("3", otherOrdinalIndex, BatchOperationState.COMPLETED, 0));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    repository.finishedOperationsCount.add(new OperationsAggData("2", Map.of("COMPLETED", 6L)));

    // when
    final var result = task.execute();

    // then - each update targets the concrete index its batch operation document lives in
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(3);
    assertThat(repository.documentUpdates)
        .extracting(DocumentUpdate::id, DocumentUpdate::index)
        .containsExactlyInAnyOrder(
            tuple("1", mainIndex), tuple("2", ordinalIndex), tuple("3", otherOrdinalIndex));
  }

  @Test
  void shouldReadAtMostTheConfiguredBatchSize() {
    // given - the write and the operations-count aggregation both scale with what is read, so the
    // read is what bounds them
    final var bounded = new BatchOperationUpdateTask(repository, 25, LOGGER, Runnable::run);

    // when
    assertThat(bounded.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then
    Mockito.verify(repository).getNotFinishedBatchOperations(25, null);
  }

  @Test
  void shouldFinalizeBatchOperationsBehindAFullPageOfRunningOnes() {
    // given - a full page of long running batch operations, and a completed one after them
    final var task = new BatchOperationUpdateTask(repository, 2, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("2", INDEX, BatchOperationState.ACTIVE, 5));
    repository.batchOperations.add(
        new NotFinishedBatchOperation("3", INDEX, BatchOperationState.COMPLETED, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("ACTIVE", 5L)));
    repository.finishedOperationsCount.add(new OperationsAggData("2", Map.of("ACTIVE", 5L)));
    repository.finishedOperationsCount.add(new OperationsAggData("3", Map.of("COMPLETED", 5L)));

    // when
    final var result = task.execute();

    // then - the same cycle pages past the running ones, so the completed one is not starved
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(3);
    assertThat(repository.documentUpdates)
        .extracting(DocumentUpdate::id)
        .containsExactlyInAnyOrder("1", "2", "3");
    Mockito.verify(repository).getNotFinishedBatchOperations(2, null);
    Mockito.verify(repository).getNotFinishedBatchOperations(2, "2");
  }

  @Test
  void shouldStopPagingOnAnEmptyPage() {
    // given - exactly two full pages
    final var task = new BatchOperationUpdateTask(repository, 2, LOGGER, Runnable::run);
    for (final var id : List.of("1", "2", "3", "4")) {
      repository.batchOperations.add(
          new NotFinishedBatchOperation(id, INDEX, BatchOperationState.ACTIVE, 5));
      repository.finishedOperationsCount.add(new OperationsAggData(id, Map.of("ACTIVE", 5L)));
    }

    // when
    final var result = task.execute();

    // then - a full page can always have a next one, so only the empty page after it ends the cycle
    assertThat(result)
        .succeedsWithin(REQUEST_TIMEOUT)
        .asInstanceOf(InstanceOfAssertFactories.type(Integer.class))
        .isEqualTo(4);
    final var afterIds = ArgumentCaptor.forClass(String.class);
    Mockito.verify(repository, Mockito.times(3))
        .getNotFinishedBatchOperations(Mockito.eq(2), afterIds.capture());
    assertThat(afterIds.getAllValues()).containsExactly(null, "2", "4");
  }

  @Test
  void shouldHalveTheReadWhenTheStoreRefusesTheWriteAsTooLarge() {
    // given - a refused write, then an accepted one
    final var task = new BatchOperationUpdateTask(repository, 100, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    Mockito.doReturn(
            CompletableFuture.failedFuture(new BulkRequestTooLargeException("circuit_breaking")))
        .when(repository)
        .bulkUpdate(Mockito.any());

    // when
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);
    Mockito.doCallRealMethod().when(repository).bulkUpdate(Mockito.any());
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then - the next cycle reads fewer batch operations, so it fans out into a smaller write
    final var reads = ArgumentCaptor.forClass(Integer.class);
    Mockito.verify(repository, Mockito.times(2))
        .getNotFinishedBatchOperations(reads.capture(), Mockito.any());
    assertThat(reads.getAllValues()).containsExactly(100, 50);
  }

  @Test
  void shouldResetTheReadAfterACycleGetsThrough() {
    // given - one refused cycle, so the read is reduced
    final var task = new BatchOperationUpdateTask(repository, 100, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    Mockito.doReturn(
            CompletableFuture.failedFuture(new BulkRequestTooLargeException("circuit_breaking")))
        .when(repository)
        .bulkUpdate(Mockito.any());
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);

    // when - the smaller cycle succeeds
    Mockito.doCallRealMethod().when(repository).bulkUpdate(Mockito.any());
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then - not sticky, since the fan-out depends on which operations the batch holds
    final var reads = ArgumentCaptor.forClass(Integer.class);
    Mockito.verify(repository, Mockito.times(3))
        .getNotFinishedBatchOperations(reads.capture(), Mockito.any());
    assertThat(reads.getAllValues()).containsExactly(100, 50, 100);
  }

  @Test
  void shouldKeepHalvingWhenALaterPageOfTheCycleIsRefused() {
    // given - two pages at the reduced read, of which only the second is refused
    final var task = new BatchOperationUpdateTask(repository, 4, LOGGER, Runnable::run);
    for (final var id : List.of("1", "2", "3", "4")) {
      repository.batchOperations.add(
          new NotFinishedBatchOperation(id, INDEX, BatchOperationState.ACTIVE, 5));
      repository.finishedOperationsCount.add(new OperationsAggData(id, Map.of("COMPLETED", 5L)));
    }
    final var refused =
        CompletableFuture.<Integer>failedFuture(
            new BulkRequestTooLargeException("circuit_breaking"));
    Mockito.doReturn(refused)
        .doCallRealMethod()
        .doReturn(refused)
        .doCallRealMethod()
        .when(repository)
        .bulkUpdate(Mockito.any());
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);

    // when - the cycle at the reduced read gets its first page through, then is refused again
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then - an accepted page does not restore the read the refused page was sized from
    Mockito.verify(repository).getNotFinishedBatchOperations(4, null);
    Mockito.verify(repository).getNotFinishedBatchOperations(2, null);
    Mockito.verify(repository).getNotFinishedBatchOperations(1, null);
  }

  @Test
  void shouldNotRestoreTheReadOnACycleWithNothingToWrite() {
    // given - one refused cycle, so the read is reduced
    final var task = new BatchOperationUpdateTask(repository, 100, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    Mockito.doReturn(
            CompletableFuture.failedFuture(new BulkRequestTooLargeException("circuit_breaking")))
        .when(repository)
        .bulkUpdate(Mockito.any());
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);

    // when - nothing is left unfinished, so the cycle writes nothing
    Mockito.doCallRealMethod().when(repository).bulkUpdate(Mockito.any());
    repository.batchOperations.clear();
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then - only a cycle that writes restores the read
    final var reads = ArgumentCaptor.forClass(Integer.class);
    Mockito.verify(repository, Mockito.times(3))
        .getNotFinishedBatchOperations(reads.capture(), Mockito.any());
    assertThat(reads.getAllValues()).containsExactly(100, 50, 50);
  }

  @Test
  void shouldNotRestoreTheReadWhenNoReadOperationIsFinalizable() {
    // given - one refused cycle, so the read is reduced
    final var task = new BatchOperationUpdateTask(repository, 100, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    Mockito.doReturn(
            CompletableFuture.failedFuture(new BulkRequestTooLargeException("circuit_breaking")))
        .when(repository)
        .bulkUpdate(Mockito.any());
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);

    // when - the cycle still reads an operation, but none of them can be finalized yet, so the
    // bulk update is empty and never reaches the store
    Mockito.doCallRealMethod().when(repository).bulkUpdate(Mockito.any());
    repository.finishedOperationsCount.clear();
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then - a cycle that wrote nothing must not restore the read, or the next one rebuilds the
    // same refused write
    final var reads = ArgumentCaptor.forClass(Integer.class);
    Mockito.verify(repository, Mockito.times(3))
        .getNotFinishedBatchOperations(reads.capture(), Mockito.any());
    assertThat(reads.getAllValues()).containsExactly(100, 50, 50);
  }

  @Test
  void shouldNotHalveTheReadForFailuresThatWritingLessCannotHelp() {
    // given
    final var task = new BatchOperationUpdateTask(repository, 100, LOGGER, Runnable::run);
    repository.batchOperations.add(
        new NotFinishedBatchOperation("1", INDEX, BatchOperationState.ACTIVE, 5));
    repository.finishedOperationsCount.add(new OperationsAggData("1", Map.of("COMPLETED", 5L)));
    Mockito.doReturn(CompletableFuture.failedFuture(new RuntimeException("unrelated")))
        .when(repository)
        .bulkUpdate(Mockito.any());

    // when
    assertThat(task.execute()).failsWithin(REQUEST_TIMEOUT);
    Mockito.doCallRealMethod().when(repository).bulkUpdate(Mockito.any());
    assertThat(task.execute()).succeedsWithin(REQUEST_TIMEOUT);

    // then
    final var reads = ArgumentCaptor.forClass(Integer.class);
    Mockito.verify(repository, Mockito.times(2))
        .getNotFinishedBatchOperations(reads.capture(), Mockito.any());
    assertThat(reads.getAllValues()).containsExactly(100, 100);
  }

  private static final class TestRepository implements BatchOperationUpdateRepository {
    List<NotFinishedBatchOperation> batchOperations = new ArrayList<>();
    List<OperationsAggData> finishedOperationsCount = new ArrayList<>();
    private final List<DocumentUpdate> documentUpdates = new ArrayList<>();

    @Override
    public CompletionStage<List<NotFinishedBatchOperation>> getNotFinishedBatchOperations(
        final int batchSize, final String afterId) {
      return CompletableFuture.completedFuture(
          batchOperations.stream()
              .sorted(Comparator.comparing(NotFinishedBatchOperation::id))
              .filter(
                  batchOperation -> afterId == null || batchOperation.id().compareTo(afterId) > 0)
              .limit(batchSize)
              .toList());
    }

    @Override
    public CompletionStage<List<OperationsAggData>> getOperationsCount(
        final Collection<String> batchOperationKeys) {
      return CompletableFuture.completedFuture(
          finishedOperationsCount.stream()
              .filter(counts -> batchOperationKeys.contains(counts.batchOperationKey()))
              .toList());
    }

    @Override
    public CompletionStage<Integer> bulkUpdate(final List<DocumentUpdate> documentUpdates) {
      this.documentUpdates.addAll(documentUpdates);
      return CompletableFuture.completedFuture(documentUpdates.size());
    }

    @Override
    public void close() throws Exception {}
  }
}
