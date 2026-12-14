/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupIdentifier;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatus;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.ObjectStoreLayer;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class DrainingBackupStoreTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private static final Backup BACKUP = mock(Backup.class);
  private static final BackupIdentifier ID = mock(BackupIdentifier.class);
  private static final BackupIdentifierWildcard WILDCARD = mock(BackupIdentifierWildcard.class);
  private static final ListOptions OPTIONS = mock(ListOptions.class);
  private static final Path TARGET_FOLDER = Path.of("restore-target");
  private static final byte[] METADATA = {1, 2};

  private final BackupStore delegate = mock(BackupStore.class);
  private final DrainingBackupStore draining = new DrainingBackupStore(delegate);

  @BeforeEach
  void setUp() {
    lenient().when(delegate.closeAsync()).thenReturn(CompletableFuture.completedFuture(null));
  }

  @ParameterizedTest
  @MethodSource("passThroughOperations")
  void shouldForwardOperationAndMirrorDelegateResult(final PassThrough<?> operation) {
    assertForwardsAndMirrorsResult(operation);
  }

  @Test
  void shouldForwardObjectStoreLayerToDelegate() {
    // given
    final ObjectStoreLayer layer = delegateStore -> delegateStore;
    final var layered = mock(ObjectStore.class);
    when(delegate.objectStore(layer)).thenReturn(layered);

    // when
    final var objectStore = draining.objectStore(layer);

    // then - the delegate places the layer inside its own concurrency limiting
    assertThat(objectStore).isSameAs(layered);
    verify(delegate, never()).objectStore();
  }

  @Test
  void shouldCloseDelegateImmediatelyWhenNothingIsInFlight() {
    // when
    final var closed = draining.closeAsync();

    // then
    assertThat(closed).isCompleted();
    verify(delegate).closeAsync();
  }

  @Test
  void shouldRejectOperationsAfterCloseWithoutCallingDelegate() {
    // given
    draining.closeAsync();

    // when
    final var rejected = draining.save(BACKUP);

    // then
    assertThat(rejected)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verify(delegate).closeAsync();
    verifyNoMoreInteractions(delegate);
  }

  @Test
  void shouldNotCompleteCloseUntilBlockedUpstreamStageCompletes() {
    // given - like S3BackupStore#save, the delegate returns a dependent stage of the actual I/O;
    // cancelling that stage does not stop or complete the upstream I/O
    final var upstreamIo = new CompletableFuture<Void>();
    when(delegate.save(BACKUP)).thenReturn(upstreamIo.thenApply(ignored -> null));
    final var callerFuture = draining.save(BACKUP);

    // when
    final var closed = draining.closeAsync();
    callerFuture.cancel(true);

    // then
    assertThat(closed).isNotDone();
    assertThat(upstreamIo).isNotDone();
    verify(delegate, never()).closeAsync();

    // when
    upstreamIo.complete(null);

    // then
    assertThat(closed).isCompleted();
    verify(delegate).closeAsync();
  }

  @Test
  void shouldNotCancelInFlightOperationsOnClose() {
    // given
    final var delegateFuture = new CompletableFuture<BackupStatus>();
    when(delegate.getStatus(ID)).thenReturn(delegateFuture);
    final var callerFuture = draining.getStatus(ID);

    // when
    final var closed = draining.closeAsync();

    // then
    assertThat(delegateFuture).isNotDone();
    assertThat(callerFuture).isNotDone();
    assertThat(closed).isNotDone();

    // when
    final var status = mock(BackupStatus.class);
    delegateFuture.complete(status);

    // then
    assertThat(callerFuture).isCompletedWithValue(status);
    assertThat(closed).isCompleted();
  }

  @Test
  void shouldNotCompleteCloseStartedWhileDelegateIsBeingInvoked() {
    // given - close races with an operation that already passed admission
    final var delegateFuture = new CompletableFuture<Void>();
    final var closedDuringInvocation = new AtomicReference<CompletableFuture<Void>>();
    when(delegate.delete(ID))
        .thenAnswer(
            invocation -> {
              closedDuringInvocation.set(draining.closeAsync());
              return delegateFuture;
            });

    // when
    draining.delete(ID);

    // then
    final var closed = closedDuringInvocation.get();
    assertThat(closed).isNotDone();

    // when
    delegateFuture.complete(null);

    // then
    assertThat(closed).isCompleted();
  }

  @Test
  void shouldReleaseInFlightSlotWhenDelegateThrows() {
    // given
    when(delegate.verifyConnection()).thenThrow(new IllegalStateException("boom"));

    // when
    final var failed = draining.verifyConnection();
    final var closed = draining.closeAsync();

    // then
    assertThat(failed)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    assertThat(closed).isCompleted();
  }

  @Test
  void shouldCloseDelegateAfterDrainTimeoutWhenOperationNeverCompletes() {
    // given
    final var bounded = new DrainingBackupStore(delegate, Duration.ofMillis(10));
    when(delegate.markDeleted(ID)).thenReturn(new CompletableFuture<>());
    bounded.markDeleted(ID);

    // when
    final var closed = bounded.closeAsync();

    // then
    assertThat(closed).succeedsWithin(TIMEOUT);
    verify(delegate).closeAsync();
  }

  private <T> void assertForwardsAndMirrorsResult(final PassThrough<T> operation) {
    // given
    final var delegateFuture = new CompletableFuture<T>();
    when(operation.call().apply(delegate)).thenReturn(delegateFuture);

    // when
    final var callerFuture = operation.call().apply(draining);
    delegateFuture.complete(operation.result());

    // then
    operation.call().apply(verify(delegate));
    verifyNoMoreInteractions(delegate);
    assertThat(callerFuture).isNotSameAs(delegateFuture).isCompletedWithValue(operation.result());
  }

  private static Stream<PassThrough<?>> passThroughOperations() {
    return Stream.of(
        new PassThrough<Void>("save", store -> store.save(BACKUP), null),
        new PassThrough<Void>("saveInProgress", store -> store.saveInProgress(BACKUP), null),
        new PassThrough<Void>(
            "completeInProgress", store -> store.completeInProgress(BACKUP), null),
        new PassThrough<Void>(
            "awaitManifestReplication", store -> store.awaitManifestReplication(ID), null),
        new PassThrough<>("getStatus", store -> store.getStatus(ID), mock(BackupStatus.class)),
        new PassThrough<>(
            "list(wildcard)", store -> store.list(WILDCARD), List.of(mock(BackupStatus.class))),
        new PassThrough<>(
            "list(wildcard, options)",
            store -> store.list(WILDCARD, OPTIONS),
            List.of(mock(BackupStatus.class))),
        new PassThrough<Void>("delete", store -> store.delete(ID), null),
        new PassThrough<>("restore", store -> store.restore(ID, TARGET_FOLDER), BACKUP),
        new PassThrough<>(
            "markFailed", store -> store.markFailed(ID, "reason"), BackupStatusCode.FAILED),
        new PassThrough<Void>(
            "markFailedIfInProgress", store -> store.markFailedIfInProgress(ID, "reason"), null),
        new PassThrough<>("markDeleted", store -> store.markDeleted(ID), BackupStatusCode.DELETED),
        new PassThrough<Void>(
            "storeBackupMetadata", store -> store.storeBackupMetadata(3, METADATA), null),
        new PassThrough<>(
            "loadBackupMetadata", store -> store.loadBackupMetadata(3), Optional.of(METADATA)),
        new PassThrough<Void>("verifyConnection", BackupStore::verifyConnection, null));
  }

  private record PassThrough<T>(
      String name, Function<BackupStore, CompletableFuture<T>> call, @Nullable T result) {

    @Override
    public String toString() {
      return name;
    }
  }
}
