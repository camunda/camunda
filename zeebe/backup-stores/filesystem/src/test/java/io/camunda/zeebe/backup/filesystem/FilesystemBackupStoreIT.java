/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static com.fasterxml.jackson.databind.SerializationFeature.WRITE_DATES_AS_TIMESTAMPS;
import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.annotation.JsonInclude.Include;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import io.camunda.zeebe.backup.api.Backup;
import io.camunda.zeebe.backup.api.BackupStatusCode;
import io.camunda.zeebe.backup.common.BackupIdentifierImpl;
import io.camunda.zeebe.backup.common.BackupStoreException.UnexpectedManifestState;
import io.camunda.zeebe.backup.common.Manifest;
import io.camunda.zeebe.backup.testkit.BackupStoreTestKit;
import io.camunda.zeebe.backup.testkit.support.TestBackupProvider;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

public class FilesystemBackupStoreIT implements BackupStoreTestKit {

  private static final ObjectMapper MAPPER =
      new ObjectMapper()
          .registerModule(new Jdk8Module())
          .registerModule(new JavaTimeModule())
          .disable(WRITE_DATES_AS_TIMESTAMPS)
          .setSerializationInclusion(Include.NON_ABSENT);

  public FilesystemBackupConfig backupConfig;
  public FilesystemBackupStore backupStore;

  @TempDir Path backupDir;

  @BeforeEach
  public void setUpStore() {
    backupConfig = new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build();
    backupStore =
        new FilesystemBackupStore(backupConfig, Executors.newVirtualThreadPerTaskExecutor());
  }

  @Override
  public FilesystemBackupStore getStore() {
    return backupStore;
  }

  @Override
  public Class<? extends Exception> getBackupInInvalidStateExceptionClass() {
    return UnexpectedManifestState.class;
  }

  @Override
  public Class<? extends Exception> getFileNotFoundExceptionClass() {
    return NoSuchFileException.class;
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  void backupShouldExistAfterStoreIsClosed(final Backup backup) {
    // given
    getStore().save(backup).join();
    final var firstStatus = getStore().getStatus(backup.id()).join();

    // when
    getStore().closeAsync().join();
    setUpStore();

    // then
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
    assertThat(status.lastModified()).isEqualTo(firstStatus.lastModified());
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  void cannotDeleteUploadingBlock(final Backup backup) {

    // given when
    uploadInProgressManifest(backup);

    // then
    assertThat(getStore().delete(backup.id()))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withRootCauseInstanceOf(UnexpectedManifestState.class)
        .withMessageContaining(
            """
                Cannot delete Backup with id '%s'\
                , must be marked as deleted."""
                .formatted(backup.id()));
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  void cannotRestoreUploadingBackup(final Backup backup, @TempDir final Path targetDir) {
    // when
    uploadInProgressManifest(backup);

    // then
    assertThat(getStore().restore(backup.id(), targetDir))
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withRootCauseInstanceOf(UnexpectedManifestState.class)
        .withMessageContaining(
            """
                Expected to restore from completed backup with id '%s', \
                but was in state 'IN_PROGRESS'"""
                .formatted(backup.id()));
  }

  @ParameterizedTest
  @MethodSource("provideBackups")
  void parentDirectoriesAreDeletedAfterDeletion(final Backup backup) {
    // given
    getStore().save(backup).join();
    getStore().markDeleted(backup.id()).join();

    // when
    getStore().delete(backup.id()).join();

    // then
    final var partitionContentsDir =
        backupDir.resolve("contents").resolve(String.valueOf(backup.id().partitionId()));
    final var partitionManifestsDir =
        backupDir.resolve("manifests").resolve(String.valueOf(backup.id().partitionId()));
    if (backup.snapshot().files().isEmpty() && backup.segments().files().isEmpty()) {
      assertThat(partitionContentsDir).doesNotExist();
    } else {
      assertThat(partitionContentsDir).isEmptyDirectory();
    }
    assertThat(partitionManifestsDir).isEmptyDirectory();
  }

  @Test
  void parentDirectoriesShouldNotBeDeletedIfNotEmpty() throws IOException {
    // given
    final var node1BackupId = new BackupIdentifierImpl(1, 2, 3);
    final var node2BackupId = new BackupIdentifierImpl(2, 2, 3);
    final var node1Backup = TestBackupProvider.simpleBackupWithId(node1BackupId);
    final var node2Backup = TestBackupProvider.simpleBackupWithId(node2BackupId);

    getStore().save(node1Backup).join();
    getStore().markDeleted(node1Backup.id()).join();
    getStore().save(node2Backup).join();

    // when
    getStore().delete(node1Backup.id()).join();

    // then
    final var partitionContentsDir =
        backupDir.resolve("contents").resolve(String.valueOf(node2Backup.id().partitionId()));
    final var partitionManifestsDir =
        backupDir.resolve("manifests").resolve(String.valueOf(node2Backup.id().partitionId()));
    assertThat(partitionContentsDir).isNotEmptyDirectory();
    assertThat(partitionManifestsDir).isNotEmptyDirectory();
  }

  @Test
  void shouldSuccessfullyVerifyConnectionWhenDirectoryIsWritable() {
    // given - backupStore is already set up with writable TempDir in @BeforeEach

    // when/then
    assertThat(backupStore.verifyConnection()).succeedsWithin(Duration.ofSeconds(10));
  }

  @Test
  void shouldFailVerifyConnectionWhenDirectoryIsNotWritable(@TempDir final Path readOnlyDir)
      throws IOException {
    // given
    final var readOnlyConfig =
        new FilesystemBackupConfig.Builder().withBasePath(readOnlyDir.toString()).build();
    final var readOnlyStore =
        new FilesystemBackupStore(readOnlyConfig, Executors.newVirtualThreadPerTaskExecutor());

    // when dir is readonly
    final var permissions = PosixFilePermissions.fromString("r-xr-xr-x");
    Files.setPosixFilePermissions(readOnlyDir, permissions);

    // then
    assertThat(readOnlyStore.verifyConnection())
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withMessageContaining("is not writable");
  }

  @Test
  void shouldFailVerifyConnectionWhenDirectoryDoesNotExist(@TempDir final Path tempDir)
      throws IOException {
    // given
    final var nonExistentDir = tempDir.resolve("new-backup-dir");
    final var config =
        new FilesystemBackupConfig.Builder().withBasePath(nonExistentDir.toString()).build();
    final var store =
        new FilesystemBackupStore(config, Executors.newVirtualThreadPerTaskExecutor());

    // when delete directory
    FileUtil.deleteFolder(nonExistentDir);
    assertThat(nonExistentDir).doesNotExist();

    // then
    assertThat(store.verifyConnection())
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableOfType(Throwable.class)
        .withMessageContaining("does not exist");
  }

  @Test
  void shouldNotCreateContentsEntriesForManifestOnlyBackup() throws IOException {
    // given
    final var backup = TestBackupProvider.manifestOnlyBackup();

    // when
    getStore().save(backup).join();

    // then
    final Path contentsDir = backupDir.resolve("contents");
    try (final var entries = Files.list(contentsDir)) {
      assertThat(entries).isEmpty();
    }
    final var status = getStore().getStatus(backup.id()).join();
    assertThat(status.statusCode()).isEqualTo(BackupStatusCode.COMPLETED);
    assertThat(status.descriptor()).contains(backup.descriptor());
  }

  void uploadInProgressManifest(final Backup backup) {
    final var manifest = Manifest.createInProgress(backup);
    final byte[] serializedManifest;

    final ManifestManager manifestManager = new ManifestManager(backupDir.resolve("manifests"));
    try {
      final var path = manifestManager.manifestPath(manifest);
      Files.createDirectories(path.getParent());

      serializedManifest = MAPPER.writeValueAsBytes(manifest);
      Files.write(path, serializedManifest, StandardOpenOption.CREATE_NEW);
    } catch (final IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
