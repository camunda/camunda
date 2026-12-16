/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.broker.system.partitions.impl.steps;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.stream.Stream;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

final class PartitionScopedBackupStoreTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(5);

  private static final Backup BACKUP = mock(Backup.class);
  private static final BackupIdentifier ID = mock(BackupIdentifier.class);
  private static final BackupIdentifierWildcard WILDCARD = mock(BackupIdentifierWildcard.class);
  private static final ListOptions OPTIONS = mock(ListOptions.class);
  private static final Path TARGET_FOLDER = Path.of("restore-target");
  private static final byte[] METADATA = {1, 2};

  private final BackupStore delegate = mock(BackupStore.class);
  private final PartitionBackupCoordinator coordinator = new PartitionBackupCoordinator();
  private final PartitionScopedBackupStore scoped =
      new PartitionScopedBackupStore(delegate, coordinator);

  @Test
  void shouldForwardObjectStoreLayerToSharedStore() {
    // given
    final ObjectStoreLayer layer = delegateStore -> delegateStore;
    final var layered = mock(ObjectStore.class);
    when(delegate.objectStore(layer)).thenReturn(layered);

    // when
    final var objectStore = scoped.objectStore(layer);

    // then - the shared store places the layer inside its own concurrency limiting
    assertThat(objectStore).isSameAs(layered);
    verify(delegate, never()).objectStore();
  }

  @Test
  void shouldRejectObjectStoreAfterClose() {
    // given
    scoped.closeAsync();

    // when / then
    assertThatThrownBy(scoped::objectStore).isInstanceOf(IllegalStateException.class);
    assertThatThrownBy(() -> scoped.objectStore(delegateStore -> delegateStore))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(delegate);
  }

  @ParameterizedTest
  @MethodSource("passThroughOperations")
  void shouldForwardOperationAndMirrorDelegateResult(final PassThrough<?> operation) {
    assertForwardsAndMirrorsResult(operation);
  }

  @ParameterizedTest
  @MethodSource("passThroughOperations")
  void shouldCloseImmediatelyWhileOperationIsInFlight(final PassThrough<?> operation) {
    // given
    when(operation.call().apply(delegate)).thenReturn(new CompletableFuture<>());
    final var inFlight = operation.call().apply(scoped);

    // when
    final var closed = scoped.closeAsync();

    // then
    assertThat(closed).isCompleted();
    assertThat(inFlight).isNotDone();
    verify(delegate, never()).closeAsync();
  }

  @ParameterizedTest
  @MethodSource("passThroughOperations")
  void shouldRejectOperationsAfterCloseWithoutCallingDelegate(final PassThrough<?> operation) {
    // given
    scoped.closeAsync();

    // when
    final var rejected = operation.call().apply(scoped);

    // then
    assertThat(rejected)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class);
    verifyNoInteractions(delegate);
  }

  @Test
  void shouldNotCancelInFlightOperationOnClose() {
    // given
    final var delegateFuture = new CompletableFuture<BackupStatus>();
    when(delegate.getStatus(ID)).thenReturn(delegateFuture);
    final var callerFuture = scoped.getStatus(ID);
    scoped.closeAsync();

    // when
    final var status = mock(BackupStatus.class);
    delegateFuture.complete(status);

    // then
    assertThat(callerFuture).isCompletedWithValue(status);
  }

  @Test
  void shouldCloseWithoutWaitingForInFlightSaveWhichThePartitionCanAwait() {
    // given
    final var save = new CompletableFuture<Void>();
    when(delegate.save(BACKUP)).thenReturn(save);
    final var saved = scoped.save(BACKUP);

    // when
    final var closed = scoped.closeAsync();
    final var savesFinished = coordinator.awaitSaves();

    // then
    assertThat(closed).isCompleted();
    assertThat(savesFinished).isNotDone();

    // when
    save.completeExceptionally(new RuntimeException("upload failed"));

    // then
    assertThat(saved).isCompletedExceptionally();
    assertThat(savesFinished).isCompleted();
  }

  @Test
  void shouldWriteMetadataOfNewerHandleOnlyAfterInFlightWriteOfSupersededHandle() {
    // given - the former leader's write is still running in the store
    final List<String> started = new ArrayList<>();
    final var oldWrite = new CompletableFuture<Void>();
    final byte[] oldMetadata = {1};
    final byte[] newMetadata = {2};
    when(delegate.storeBackupMetadata(3, oldMetadata))
        .thenAnswer(
            invocation -> {
              started.add("old");
              return oldWrite;
            });
    when(delegate.storeBackupMetadata(3, newMetadata))
        .thenAnswer(
            invocation -> {
              started.add("new");
              return CompletableFuture.completedFuture(null);
            });
    final var oldStored = scoped.storeBackupMetadata(3, oldMetadata);

    // when - the partition steps down and becomes leader again on this broker
    scoped.closeAsync();
    final var newHandle = new PartitionScopedBackupStore(delegate, coordinator);
    final var newStored = newHandle.storeBackupMetadata(3, newMetadata);

    // then - the newer write waits for the running one
    assertThat(newStored).isNotDone();
    assertThat(started).containsExactly("old");

    // when
    oldWrite.complete(null);

    // then
    assertThat(oldStored).isCompleted();
    assertThat(newStored).isCompleted();
    assertThat(started).containsExactly("old", "new");
  }

  @Test
  void shouldRejectQueuedMetadataWriteOfSupersededHandle() {
    // given - a write is queued behind a running one of the same handle
    final List<String> started = new ArrayList<>();
    final var firstWrite = new CompletableFuture<Void>();
    final byte[] firstMetadata = {1};
    final byte[] staleMetadata = {2};
    final byte[] newMetadata = {3};
    when(delegate.storeBackupMetadata(3, firstMetadata))
        .thenAnswer(
            invocation -> {
              started.add("first");
              return firstWrite;
            });
    when(delegate.storeBackupMetadata(3, newMetadata))
        .thenAnswer(
            invocation -> {
              started.add("new");
              return CompletableFuture.completedFuture(null);
            });
    scoped.storeBackupMetadata(3, firstMetadata);
    final var staleStored = scoped.storeBackupMetadata(3, staleMetadata);

    // when - a newer handle is opened before the queued write starts
    final var newHandle = new PartitionScopedBackupStore(delegate, coordinator);
    final var newStored = newHandle.storeBackupMetadata(3, newMetadata);
    firstWrite.complete(null);

    // then - the queued write is skipped and the newer one is the last write
    assertThat(staleStored)
        .failsWithin(TIMEOUT)
        .withThrowableOfType(ExecutionException.class)
        .withCauseInstanceOf(IllegalStateException.class)
        .withMessageContaining("Backup store handle is closed");
    assertThat(newStored).isCompleted();
    assertThat(started).containsExactly("first", "new");
    verify(delegate, never()).storeBackupMetadata(3, staleMetadata);
  }

  private <T> void assertForwardsAndMirrorsResult(final PassThrough<T> operation) {
    // given
    final var delegateFuture = new CompletableFuture<T>();
    when(operation.call().apply(delegate)).thenReturn(delegateFuture);

    // when
    final var callerFuture = operation.call().apply(scoped);
    delegateFuture.complete(operation.result());

    // then
    operation.call().apply(verify(delegate));
    verifyNoMoreInteractions(delegate);
    assertThat(callerFuture).isCompletedWithValue(operation.result());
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
