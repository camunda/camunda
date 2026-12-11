/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

import io.camunda.zeebe.backup.common.BackupStorePaths;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class FilesystemBackupStoreTest {

  @TempDir Path backupDir;
  private FilesystemBackupStore store;

  @BeforeEach
  void setUp() {
    store =
        new FilesystemBackupStore(
            new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build(),
            Executors.newVirtualThreadPerTaskExecutor());
  }

  @AfterEach
  void tearDown() throws Exception {
    if (supportsPosixPermissions() && Files.exists(metadataDirectory())) {
      Files.setPosixFilePermissions(
          metadataDirectory(), PosixFilePermissions.fromString("rwxr-xr-x"));
    }
    store.closeAsync().join();
  }

  @Test
  void shouldKeepPreviousMetadataReadableWhenReplacingItFailsAndInstallTheRetry() throws Exception {
    // given
    final var previous = "{\"version\":1,\"checkpoints\":[1]}".getBytes(StandardCharsets.UTF_8);
    final var next = "{\"version\":1,\"checkpoints\":[1,2]}".getBytes(StandardCharsets.UTF_8);
    assumeThat(supportsPosixPermissions())
        .describedAs("the test revokes write access with POSIX permissions")
        .isTrue();
    store.storeBackupMetadata(1, previous).join();
    Files.setPosixFilePermissions(
        metadataDirectory(), PosixFilePermissions.fromString("r-xr-xr-x"));
    assumeThat(Files.isWritable(metadataDirectory()))
        .describedAs("a read-only directory only rejects writes when not running as root")
        .isFalse();

    // when
    final var failedWrite = store.storeBackupMetadata(1, next);

    // then
    assertThat(failedWrite).failsWithin(Duration.ofSeconds(10));
    assertThat(store.loadBackupMetadata(1).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(previous));

    // when
    Files.setPosixFilePermissions(
        metadataDirectory(), PosixFilePermissions.fromString("rwxr-xr-x"));
    store.storeBackupMetadata(1, next).join();

    // then - only the metadata file remains, holding the retried content
    assertThat(store.loadBackupMetadata(1).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(next));
    try (final var files = Files.list(metadataDirectory())) {
      assertThat(files)
          .extracting(path -> path.getFileName().toString())
          .containsExactly(BackupStorePaths.METADATA_OBJECT_NAME);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"rw-------", "rw-r-----"})
  void shouldKeepThePermissionsOfReplacedMetadata(final String permissions) throws Exception {
    // given
    assumeThat(supportsPosixPermissions())
        .describedAs("the test sets POSIX permissions on the metadata file")
        .isTrue();
    store.storeBackupMetadata(1, "{\"version\":1}".getBytes(StandardCharsets.UTF_8)).join();
    final var metadataFile = metadataDirectory().resolve(BackupStorePaths.METADATA_OBJECT_NAME);
    Files.setPosixFilePermissions(metadataFile, PosixFilePermissions.fromString(permissions));

    // when
    store.storeBackupMetadata(1, "{\"version\":2}".getBytes(StandardCharsets.UTF_8)).join();

    // then
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(metadataFile)))
        .isEqualTo(permissions);
  }

  @Test
  void shouldReplaceMetadataItsOwnerMayOnlyWrite() throws Exception {
    // given
    final var next = "{\"version\":2}".getBytes(StandardCharsets.UTF_8);
    assumeThat(supportsPosixPermissions())
        .describedAs("the test sets POSIX permissions on the metadata file")
        .isTrue();
    store.storeBackupMetadata(1, "{\"version\":1}".getBytes(StandardCharsets.UTF_8)).join();
    final var metadataFile = metadataDirectory().resolve(BackupStorePaths.METADATA_OBJECT_NAME);
    Files.setPosixFilePermissions(metadataFile, PosixFilePermissions.fromString("-w-------"));
    assumeThat(Files.isReadable(metadataFile))
        .describedAs("a write-only file only denies reading when not running as root")
        .isFalse();

    // when
    final var write = store.storeBackupMetadata(1, next);

    // then
    assertThat(write).succeedsWithin(Duration.ofSeconds(10));
    assertThat(PosixFilePermissions.toString(Files.getPosixFilePermissions(metadataFile)))
        .isEqualTo("-w-------");
    Files.setPosixFilePermissions(metadataFile, PosixFilePermissions.fromString("rw-------"));
    assertThat(Files.readAllBytes(metadataFile)).containsExactly(next);
  }

  @Test
  void shouldCreateMissingMetadataDirectories() {
    // given
    final var content = "{\"version\":1}".getBytes(StandardCharsets.UTF_8);

    // when
    store.storeBackupMetadata(2, content).join();

    // then
    assertThat(store.loadBackupMetadata(2).join())
        .hasValueSatisfying(stored -> assertThat(stored).containsExactly(content));
  }

  @Test
  void shouldFlushTheBasePathWhenCreatingTheMetadataDirectory() {
    // given
    final var basePath = backupDir.resolve("fresh");

    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      // when
      final var freshStore =
          new FilesystemBackupStore(
              new FilesystemBackupConfig.Builder().withBasePath(basePath.toString()).build(),
              new CallingThreadExecutor());

      // then - the metadata directory survives a crash before the first upload
      fileUtil.verify(() -> FileUtil.flushDirectory(basePath));
      freshStore.closeAsync().join();
    }
  }

  @Test
  void shouldRetryTheParentFlushOfADirectoryCreatedByAFailedWrite() {
    // given - flushing the new partition directory into its parent fails once
    final var metadataBaseDir = backupDir.resolve(BackupStorePaths.METADATA_DIRECTORY_NAME);
    final var content = "{\"version\":1}".getBytes(StandardCharsets.UTF_8);
    final var failFlush = new AtomicBoolean(true);

    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      fileUtil
          .when(() -> FileUtil.flushDirectory(metadataBaseDir))
          .thenAnswer(
              invocation -> {
                if (failFlush.getAndSet(false)) {
                  throw new IOException("flush failed");
                }
                return invocation.callRealMethod();
              });
      fileUtil.clearInvocations();
      final var callingThreadStore =
          new FilesystemBackupStore(
              new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build(),
              new CallingThreadExecutor());
      assertThat(callingThreadStore.storeBackupMetadata(3, content))
          .failsWithin(Duration.ofSeconds(10));
      assertThat(Files.isDirectory(metadataBaseDir.resolve("3"))).isTrue();

      // when
      callingThreadStore.storeBackupMetadata(3, content).join();

      // then - the retry flushes the directory the failed write created before writing into it
      fileUtil.verify(() -> FileUtil.flushDirectory(metadataBaseDir), times(2));
      assertThat(callingThreadStore.loadBackupMetadata(3).join())
          .hasValueSatisfying(stored -> assertThat(stored).containsExactly(content));
      callingThreadStore.closeAsync().join();
    }
  }

  @Test
  void shouldRecreateAndFlushAMetadataDirectoryRemovedAfterAWrite() throws IOException {
    // given
    final var metadataBaseDir = backupDir.resolve(BackupStorePaths.METADATA_DIRECTORY_NAME);
    final var partitionDir = metadataBaseDir.resolve("4");
    final var content = "{\"version\":1}".getBytes(StandardCharsets.UTF_8);

    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      final var callingThreadStore =
          new FilesystemBackupStore(
              new FilesystemBackupConfig.Builder().withBasePath(backupDir.toString()).build(),
              new CallingThreadExecutor());
      callingThreadStore.storeBackupMetadata(4, content).join();
      FileUtil.deleteFolder(partitionDir);
      fileUtil.clearInvocations();

      // when
      callingThreadStore.storeBackupMetadata(4, content).join();

      // then - the directory is created again and flushed into its parent before it is used
      fileUtil.verify(() -> FileUtil.flushDirectory(metadataBaseDir));
      assertThat(callingThreadStore.loadBackupMetadata(4).join())
          .hasValueSatisfying(stored -> assertThat(stored).containsExactly(content));
      callingThreadStore.closeAsync().join();
    }
  }

  private boolean supportsPosixPermissions() throws IOException {
    return Files.getFileStore(backupDir).supportsFileAttributeView(PosixFileAttributeView.class);
  }

  private Path metadataDirectory() {
    return backupDir.resolve(BackupStorePaths.METADATA_DIRECTORY_NAME).resolve("1");
  }

  /** Runs tasks on the calling thread, where the test's static mock of {@link FileUtil} applies. */
  private static final class CallingThreadExecutor extends AbstractExecutorService {
    private boolean shutdown;

    @Override
    public void execute(final Runnable command) {
      command.run();
    }

    @Override
    public void shutdown() {
      shutdown = true;
    }

    @Override
    public List<Runnable> shutdownNow() {
      shutdown = true;
      return List.of();
    }

    @Override
    public boolean isShutdown() {
      return shutdown;
    }

    @Override
    public boolean isTerminated() {
      return shutdown;
    }

    @Override
    public boolean awaitTermination(final long timeout, final TimeUnit unit) {
      return true;
    }
  }
}
