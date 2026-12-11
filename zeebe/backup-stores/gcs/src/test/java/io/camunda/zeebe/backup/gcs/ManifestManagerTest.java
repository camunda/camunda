/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.gcs;

import com.google.api.gax.paging.Page;
import com.google.cloud.storage.Blob;
import com.google.cloud.storage.BlobId;
import com.google.cloud.storage.BlobInfo;
import com.google.cloud.storage.BucketInfo;
import com.google.cloud.storage.Storage;
import com.google.cloud.storage.Storage.BlobListOption;
import com.google.cloud.storage.Storage.BlobTargetOption;
import com.google.cloud.storage.StorageException;
import io.camunda.zeebe.backup.api.BackupIdentifierWildcard;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.api.ListOptions;
import io.camunda.zeebe.backup.common.BackupDescriptorImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupIdentifierWildcardImpl;
import io.camunda.zeebe.backup.common.BackupImpl;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.common.Manifest.StatusCode;
import io.camunda.zeebe.backup.common.NamedFileSetImpl;
import io.camunda.zeebe.protocol.record.value.management.CheckpointType;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.concurrent.Executors;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

final class ManifestManagerTest {
  @Test
  void shouldCreateInitialManifest() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(
                Map.of("snapshotFile1", Path.of("file1"), "snapshotFile2", Path.of("file2"))),
            new NamedFileSetImpl(Map.of("segmentFile1", Path.of("file3"))));
    final var expected = Manifest.createInProgress(backup);

    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(1L);
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenReturn(blob);

    // when
    final var persisted = manager.createInitialManifest(backup);

    // then
    Assertions.assertThat(persisted.generation()).isEqualTo(1L);
    Assertions.assertThat(persisted.manifest())
        .usingRecursiveComparison()
        .ignoringFields("modifiedAt", "createdAt")
        .isEqualTo(expected);
  }

  @Test
  void shouldRejectStaleCompletionWhenManifestGenerationChanged() throws IOException {
    // given - the IN_PROGRESS manifest was read at generation 7, then changed concurrently
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(7L);
    Mockito.when(blob.getContent())
        .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(Manifest.createInProgress(backup)));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(412, "conditionNotMet"));

    // when / then
    Assertions.assertThatThrownBy(() -> manager.completeInProgressManifest(backup))
        .isInstanceOf(UnexpectedManifestState.class);
    final var options = ArgumentCaptor.forClass(BlobTargetOption.class);
    Mockito.verify(client)
        .create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), options.capture());
    Assertions.assertThat(options.getAllValues()).contains(BlobTargetOption.generationMatch(7L));
  }

  @Test
  void shouldMarkInProgressManifestFailedAtGenerationItWasReadAt() throws IOException {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup = manifestOnlyBackup();
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(7L);
    Mockito.when(blob.getContent())
        .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(Manifest.createInProgress(backup)));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

    // when
    manager.markAsFailedIfInProgress(backup.id(), "leader changed");

    // then
    final var content = ArgumentCaptor.forClass(byte[].class);
    final var options = ArgumentCaptor.forClass(BlobTargetOption.class);
    Mockito.verify(client)
        .create(Mockito.any(BlobInfo.class), content.capture(), options.capture());
    final var written = ManifestManager.MAPPER.readValue(content.getValue(), Manifest.class);
    Assertions.assertThat(written.statusCode()).isEqualTo(StatusCode.FAILED);
    Assertions.assertThat(written.asFailed().failureReason()).isEqualTo("leader changed");
    Assertions.assertThat(options.getAllValues()).contains(BlobTargetOption.generationMatch(7L));
  }

  @ParameterizedTest
  @ValueSource(ints = {404, 412})
  void shouldLeaveManifestChangedAfterItWasReadInProgress(final int code) throws IOException {
    // given - the IN_PROGRESS manifest was completed, failed, or deleted after it was read
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup = manifestOnlyBackup();
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(7L);
    Mockito.when(blob.getContent())
        .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(Manifest.createInProgress(backup)));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(code, "conditionNotMet"));

    // when / then - the rejected conditional write does not fail the caller
    Assertions.assertThatCode(() -> manager.markAsFailedIfInProgress(backup.id(), "leader changed"))
        .doesNotThrowAnyException();
  }

  @Test
  void shouldNotMarkCompletedManifestFailedIfInProgress() throws IOException {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup = manifestOnlyBackup();
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getContent())
        .thenReturn(
            ManifestManager.MAPPER.writeValueAsBytes(Manifest.createInProgress(backup).complete()));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

    // when
    manager.markAsFailedIfInProgress(backup.id(), "leader changed");

    // then
    Mockito.verify(client, Mockito.never())
        .create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any());
  }

  @Test
  void shouldLeaveManifestDeletedBeforeItsContentWasReadWhenMarkingFailedIfInProgress() {
    // given - the manifest was deleted between looking it up and reading its content
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getContent()).thenThrow(new StorageException(404, "Not Found"));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

    // when / then
    Assertions.assertThatCode(
            () ->
                manager.markAsFailedIfInProgress(
                    new BackupIdentifierImpl(1, 2, 3), "leader changed"))
        .doesNotThrowAnyException();
    Mockito.verify(client, Mockito.never())
        .create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any());
  }

  @Test
  void shouldNotCreateMissingManifestWhenMarkingFailedIfInProgress() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());

    // when
    manager.markAsFailedIfInProgress(new BackupIdentifierImpl(1, 2, 3), "leader changed");

    // then
    Mockito.verify(client, Mockito.never())
        .create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any());
  }

  private static BackupImpl manifestOnlyBackup() {
    return new BackupImpl(
        new BackupIdentifierImpl(1, 2, 3),
        new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of()));
  }

  @Test
  void shouldRejectCompletionOfFailedManifest() throws IOException {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var id = new BackupIdentifierImpl(1, 2, 3);
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getContent())
        .thenReturn(
            ManifestManager.MAPPER.writeValueAsBytes(Manifest.createFailed(id, "leader changed")));
    Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);
    final var backup =
        new BackupImpl(
            id,
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    // when / then
    Assertions.assertThatThrownBy(() -> manager.completeInProgressManifest(backup))
        .isInstanceOf(UnexpectedManifestState.class);
    Mockito.verify(client, Mockito.never())
        .create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any());
  }

  @Test
  void shouldCompleteManifest() throws IOException {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(
                Map.of("snapshotFile1", Path.of("file1"), "snapshotFile2", Path.of("file2"))),
            new NamedFileSetImpl(Map.of("segmentFile1", Path.of("file3"))));
    final var expectedManifest = Manifest.createInProgress(backup).complete();

    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(1L);
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenReturn(blob);
    final var persisted = manager.createInitialManifest(backup);

    // when
    manager.completeManifest(persisted);

    // then
    final var captor = ArgumentCaptor.forClass(byte[].class);
    Mockito.verify(client)
        .create(
            Mockito.any(BlobInfo.class),
            captor.capture(),
            Mockito.eq(BlobTargetOption.generationMatch(persisted.generation())));

    final var actualManifest = ManifestManager.MAPPER.readValue(captor.getValue(), Manifest.class);
    Assertions.assertThat(actualManifest)
        .usingRecursiveComparison()
        .ignoringFields("modifiedAt", "createdAt")
        .isEqualTo(expectedManifest);
    Assertions.assertThat(actualManifest.createdAt()).isEqualTo(persisted.manifest().createdAt());
  }

  @Test
  void shouldThrowWhenManifestAlreadyExists() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    // when
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(412, "expected"));

    // then
    Assertions.assertThatThrownBy(() -> manager.createInitialManifest(backup))
        .isInstanceOf(UnexpectedManifestState.class)
        .hasMessageContaining("but already exists");
  }

  @Test
  void shouldThrowWhenUnexpectedStorageExceptionOccurs() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    // when
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(500, "expected but unhandled"));

    // then
    Assertions.assertThatThrownBy(() -> manager.createInitialManifest(backup))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("expected but unhandled");
  }

  @Test
  void shouldThrowWhenManifestChangedBeforeCompletion() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(1L);

    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenReturn(blob);

    final var persisted = manager.createInitialManifest(backup);

    // when
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(412, "expected"));

    // then
    Assertions.assertThatThrownBy(() -> manager.completeManifest(persisted))
        .isInstanceOf(UnexpectedManifestState.class)
        .hasMessageContaining("modification was detected");
  }

  @Test
  void shouldThrowWhenCompletingManifestThrowsUnexpectedStorageException() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));

    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getGeneration()).thenReturn(1L);

    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenReturn(blob);

    final var persisted = manager.createInitialManifest(backup);

    // when
    Mockito.when(
            client.create(Mockito.any(BlobInfo.class), Mockito.any(byte[].class), Mockito.any()))
        .thenThrow(new StorageException(500, "expected but unhandled"));

    // then
    Assertions.assertThatThrownBy(() -> manager.completeManifest(persisted))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("expected but unhandled");
  }

  @Test
  void shouldRetryListBackupStatusesWhenNonHttpIoStorageExceptionOccurs() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));
    final var manifest = Manifest.createInProgress(backup).complete();
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getName()).thenReturn("basePath/manifests/2/3/1/manifest.json");
    Mockito.when(blob.getMetadata()).thenReturn(ManifestMetadata.fromManifest(manifest));
    final var page = mockBlobPage(blob);
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(
            new StorageException(
                new IOException("universe domain metadata request failed while listing manifests")))
        .thenReturn(page);
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    // when
    final var statuses = manager.listBackupStatuses(wildcard, ListOptions.all());

    // then
    Assertions.assertThat(statuses)
        .singleElement()
        .satisfies(
            status -> {
              Assertions.assertThat(status.id()).isEqualTo(backup.id());
              Assertions.assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
            });
    Mockito.verify(client, Mockito.times(2))
        .list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldRetryListBackupStatusesWhenNonHttpIoStorageExceptionIsWrapped() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var backup =
        new BackupImpl(
            new BackupIdentifierImpl(1, 2, 3),
            new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
            new NamedFileSetImpl(Map.of()),
            new NamedFileSetImpl(Map.of()));
    final var manifest = Manifest.createInProgress(backup).complete();
    final var blob = Mockito.mock(Blob.class);
    Mockito.when(blob.getName()).thenReturn("basePath/manifests/2/3/1/manifest.json");
    Mockito.when(blob.getMetadata()).thenReturn(ManifestMetadata.fromManifest(manifest));
    final var page = mockBlobPage(blob);
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(
            new RuntimeException(
                new StorageException(
                    new IOException(
                        "universe domain metadata request failed while listing manifests"))))
        .thenReturn(page);
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    // when
    final var statuses = manager.listBackupStatuses(wildcard, ListOptions.all());

    // then
    Assertions.assertThat(statuses)
        .singleElement()
        .satisfies(
            status -> {
              Assertions.assertThat(status.id()).isEqualTo(backup.id());
              Assertions.assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
            });
    Mockito.verify(client, Mockito.times(2))
        .list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldNotRetryListBackupStatusesWhenStorageExceptionIsNotIoBacked() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(new StorageException(0, "not an I/O failure"));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    // when/then
    Assertions.assertThatThrownBy(() -> manager.listBackupStatuses(wildcard, ListOptions.all()))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("not an I/O failure");
    Mockito.verify(client).list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldNotLoopWhenListBackupStatusesStorageExceptionCauseChainCycles() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(new StorageException(0, "cyclic cause", new CyclicCauseException()));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    // when/then
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () ->
            Assertions.assertThatThrownBy(
                    () -> manager.listBackupStatuses(wildcard, ListOptions.all()))
                .isInstanceOf(StorageException.class)
                .hasMessageContaining("cyclic cause"));
    Mockito.verify(client).list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldNotRetryListBackupStatusesWhenErrorIsNotTransient() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(new StorageException(400, "bad request"));
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    // when/then
    Assertions.assertThatThrownBy(() -> manager.listBackupStatuses(wildcard, ListOptions.all()))
        .isInstanceOf(StorageException.class)
        .hasMessageContaining("bad request");
    Mockito.verify(client).list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldNotLoopForeverWhenRetryCauseChainIsCyclic() {
    // given
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.empty(), BackupIdentifierWildcard.CheckpointPattern.any());

    final var firstCause = new Exception("first cause");
    final var secondCause = new Exception("second cause");
    firstCause.initCause(secondCause);
    secondCause.initCause(firstCause);

    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenThrow(new RuntimeException("cyclic failure", firstCause));

    // when / then
    org.junit.jupiter.api.Assertions.assertTimeoutPreemptively(
        Duration.ofSeconds(5),
        () -> {
          Assertions.assertThatThrownBy(
                  () -> manager.listBackupStatuses(wildcard, ListOptions.all()))
              .isInstanceOf(RuntimeException.class)
              .hasMessageContaining("cyclic failure");
        });
    Mockito.verify(client).list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class));
  }

  @Test
  void shouldDownloadOnlySelectedManifestsWithoutMetadata() throws IOException {
    // given: five manifests written before metadata was introduced, so listing yields no statuses
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var blobs =
        List.of(
            manifestBlobWithoutMetadata(1),
            manifestBlobWithoutMetadata(2),
            manifestBlobWithoutMetadata(3),
            manifestBlobWithoutMetadata(4),
            manifestBlobWithoutMetadata(5));
    final var page = mockBlobPage(blobs);
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenReturn(page);
    Mockito.when(client.readAllBytes(Mockito.any(BlobId.class)))
        .thenAnswer(
            invocation -> {
              final BlobId blobId = invocation.getArgument(0);
              final var checkpointId = Long.parseLong(blobId.getName().split("/")[3]);
              return ManifestManager.MAPPER.writeValueAsBytes(
                  Manifest.createInProgress(backup(new BackupIdentifierImpl(1, 2, checkpointId)))
                      .complete());
            });
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(2), BackupIdentifierWildcard.CheckpointPattern.any());

    // when
    final var statuses =
        manager.listBackupStatuses(
            wildcard, ListOptions.newestFirst(OptionalLong.empty(), OptionalInt.of(2)));

    // then
    Assertions.assertThat(statuses)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(5L, 4L);
    final var downloaded = ArgumentCaptor.forClass(BlobId.class);
    Mockito.verify(client, Mockito.times(2)).readAllBytes(downloaded.capture());
    Assertions.assertThat(downloaded.getAllValues())
        .extracting(BlobId::getName)
        .containsExactlyInAnyOrder(
            "basePath/manifests/2/5/1/manifest.json", "basePath/manifests/2/4/1/manifest.json");
  }

  @Test
  void shouldSkipManifestDeletedBetweenListingAndDownload() throws IOException {
    // given: retention's own earlier deletion of checkpoint 4 is still draining through the
    // 16-permit semaphore when this listing selects it for download
    final var client = Mockito.mock(Storage.class);
    final var manager =
        new ManifestManager(
            client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
    final var blobs = List.of(manifestBlobWithoutMetadata(4), manifestBlobWithoutMetadata(5));
    final var page = mockBlobPage(blobs);
    Mockito.when(client.list(Mockito.eq("bucket"), Mockito.any(BlobListOption[].class)))
        .thenReturn(page);
    Mockito.when(client.readAllBytes(Mockito.any(BlobId.class)))
        .thenAnswer(
            invocation -> {
              final BlobId blobId = invocation.getArgument(0);
              if (blobId.getName().contains("/4/")) {
                throw new StorageException(404, "deleted concurrently");
              }
              final var checkpointId = Long.parseLong(blobId.getName().split("/")[3]);
              return ManifestManager.MAPPER.writeValueAsBytes(
                  Manifest.createInProgress(backup(new BackupIdentifierImpl(1, 2, checkpointId)))
                      .complete());
            });
    final var wildcard =
        new BackupIdentifierWildcardImpl(
            Optional.empty(), Optional.of(2), BackupIdentifierWildcard.CheckpointPattern.any());

    // when
    final var statuses = manager.listBackupStatuses(wildcard, ListOptions.all());

    // then — the deleted manifest is skipped, not a failure of the whole listing
    Assertions.assertThat(statuses)
        .extracting(status -> status.id().checkpointId())
        .containsExactly(5L);
  }

  private static Blob manifestBlobWithoutMetadata(final long checkpointId) {
    final var blob = Mockito.mock(Blob.class);
    final var blobId =
        BlobId.of("bucket", "basePath/manifests/2/%d/1/manifest.json".formatted(checkpointId));
    Mockito.when(blob.getName()).thenReturn(blobId.getName());
    Mockito.when(blob.getBlobId()).thenReturn(blobId);
    return blob;
  }

  private static BackupImpl backup(final BackupIdentifierImpl id) {
    return new BackupImpl(
        id,
        new BackupDescriptorImpl(1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
        new NamedFileSetImpl(Map.of()),
        new NamedFileSetImpl(Map.of()));
  }

  private static Page<Blob> mockBlobPage(final Blob blob) {
    return mockBlobPage(List.of(blob));
  }

  @SuppressWarnings("unchecked")
  private static Page<Blob> mockBlobPage(final List<Blob> blobs) {
    final var page = Mockito.mock(Page.class);
    Mockito.when(page.getValues()).thenReturn(blobs);
    Mockito.when(page.iterateAll()).thenReturn(blobs);
    return page;
  }

  private static final class CyclicCauseException extends RuntimeException {

    @Override
    public synchronized Throwable getCause() {
      return this;
    }
  }

  @Nested
  class ManifestDeleteTransitionTest {
    @Test
    void shouldMarkInProgressManifestAsDeleted() throws IOException {
      // given
      final var client = Mockito.mock(Storage.class);
      final var manager =
          new ManifestManager(
              client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
      final var backup =
          new BackupImpl(
              new BackupIdentifierImpl(1, 2, 3),
              new BackupDescriptorImpl(
                  1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
              new NamedFileSetImpl(Map.of()),
              new NamedFileSetImpl(Map.of()));
      final var inProgressManifest = Manifest.createInProgress(backup);

      final var blob = Mockito.mock(Blob.class);
      Mockito.when(blob.getContent())
          .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(inProgressManifest));
      Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

      // when
      manager.markAsDeleted(inProgressManifest);

      // then
      final var captor = ArgumentCaptor.forClass(byte[].class);
      Mockito.verify(client).create(Mockito.any(BlobInfo.class), captor.capture());

      final var actualManifest =
          ManifestManager.MAPPER.readValue(captor.getValue(), Manifest.class);
      Assertions.assertThat(actualManifest.statusCode()).isEqualTo(StatusCode.DELETED);
      Assertions.assertThat(actualManifest.id()).isEqualTo(inProgressManifest.id());
    }

    @Test
    void shouldMarkCompletedManifestAsDeleted() throws IOException {
      // given
      final var client = Mockito.mock(Storage.class);
      final var manager =
          new ManifestManager(
              client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
      final var backup =
          new BackupImpl(
              new BackupIdentifierImpl(1, 2, 3),
              new BackupDescriptorImpl(
                  1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
              new NamedFileSetImpl(Map.of()),
              new NamedFileSetImpl(Map.of()));
      final var completedManifest = Manifest.createInProgress(backup).complete();

      final var blob = Mockito.mock(Blob.class);
      Mockito.when(blob.getContent())
          .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(completedManifest));
      Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

      // when
      manager.markAsDeleted(completedManifest);

      // then
      final var captor = ArgumentCaptor.forClass(byte[].class);
      Mockito.verify(client).create(Mockito.any(BlobInfo.class), captor.capture());

      final var actualManifest =
          ManifestManager.MAPPER.readValue(captor.getValue(), Manifest.class);
      Assertions.assertThat(actualManifest.statusCode()).isEqualTo(StatusCode.DELETED);
      Assertions.assertThat(actualManifest.id()).isEqualTo(completedManifest.id());
    }

    @Test
    void shouldMarkFailedManifestAsDeleted() throws IOException {
      // given
      final var client = Mockito.mock(Storage.class);
      final var manager =
          new ManifestManager(
              client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
      final var backup =
          new BackupImpl(
              new BackupIdentifierImpl(1, 2, 3),
              new BackupDescriptorImpl(
                  1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
              new NamedFileSetImpl(Map.of()),
              new NamedFileSetImpl(Map.of()));
      final var failedManifest = Manifest.createInProgress(backup).fail("failure reason");

      final var blob = Mockito.mock(Blob.class);
      Mockito.when(blob.getContent())
          .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(failedManifest));
      Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

      // when
      manager.markAsDeleted(failedManifest);

      // then
      final var captor = ArgumentCaptor.forClass(byte[].class);
      Mockito.verify(client).create(Mockito.any(BlobInfo.class), captor.capture());

      final var actualManifest =
          ManifestManager.MAPPER.readValue(captor.getValue(), Manifest.class);
      Assertions.assertThat(actualManifest.statusCode()).isEqualTo(StatusCode.DELETED);
      Assertions.assertThat(actualManifest.id()).isEqualTo(failedManifest.id());
    }

    @Test
    void shouldNotUpdateAlreadyDeletedManifest() throws IOException {
      // given
      final var client = Mockito.mock(Storage.class);
      final var manager =
          new ManifestManager(
              client, BucketInfo.of("bucket"), "basePath/", Executors.newSingleThreadExecutor());
      final var backup =
          new BackupImpl(
              new BackupIdentifierImpl(1, 2, 3),
              new BackupDescriptorImpl(
                  1, 1, "version", Instant.now(), CheckpointType.MANUAL_BACKUP),
              new NamedFileSetImpl(Map.of()),
              new NamedFileSetImpl(Map.of()));
      final var deletedManifest = Manifest.createInProgress(backup).complete().delete();

      final var blob = Mockito.mock(Blob.class);
      Mockito.when(blob.getContent())
          .thenReturn(ManifestManager.MAPPER.writeValueAsBytes(deletedManifest));
      Mockito.when(client.get(Mockito.any(BlobId.class))).thenReturn(blob);

      // when
      manager.markAsDeleted(deletedManifest);

      // then - should not call create since manifest is already deleted
      Mockito.verify(client, Mockito.never()).create(Mockito.any(BlobInfo.class), Mockito.any());
    }
  }
}
