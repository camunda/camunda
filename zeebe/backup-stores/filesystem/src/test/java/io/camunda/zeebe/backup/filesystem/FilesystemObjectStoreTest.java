/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.filesystem;

import static io.camunda.zeebe.backup.filesystem.FilesystemObjectStore.STAGING_DIRECTORY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.atMost;
import static org.mockito.Mockito.mockStatic;

import io.camunda.zeebe.backup.api.BackupStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.testkit.ObjectStoreContractTest;
import io.camunda.zeebe.backup.testkit.support.TestBackupProvider;
import io.camunda.zeebe.util.FileUtil;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class FilesystemObjectStoreTest implements ObjectStoreContractTest {

  @TempDir private Path baseDir;
  private FilesystemBackupStore backupStore;

  @BeforeEach
  void setUp() {
    final var config =
        new FilesystemBackupConfig.Builder().withBasePath(baseDir.toString()).build();
    backupStore = new FilesystemBackupStore(config);
  }

  @AfterEach
  void tearDown() {
    backupStore.closeAsync().join();
  }

  @Override
  public ObjectStore store() {
    return backupStore.objectStore();
  }

  @Override
  public boolean supportsNonAsciiKeys() {
    // Java's Path encoding follows sun.jnu.encoding (LC_ALL/LANG); hosts using C/POSIX locale
    // (US-ASCII) cannot persist non-ASCII filenames.
    return Charset.forName(System.getProperty("sun.jnu.encoding", "UTF-8"))
        .newEncoder()
        .canEncode("\uE000\uD800\uDC00");
  }

  @Test
  void shouldRejectSelectionContainingAStagingKeyBeforeDeleting() {
    // given
    store().put("keep", new byte[0]);

    // when / then
    assertThatThrownBy(() -> store().delete(List.of("keep", STAGING_DIRECTORY + "/file")))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(store().head("keep")).isPresent();
  }

  @Test
  void shouldScopeObjectsUnderStreamingDirectoryIsolatedFromBackupStore() throws IOException {
    // given
    final var manifestFile = baseDir.resolve("manifests/1/1/0/manifest.json");
    Files.createDirectories(manifestFile.getParent());
    Files.write(manifestFile, new byte[] {7});

    // when
    store().put("cluster/tenant/seg.seg", new byte[] {1, 2});
    store().deletePrefix("manifests/");

    // then
    assertThat(objectStoreRoot().resolve("cluster/tenant/seg.seg"))
        .hasBinaryContent(new byte[] {1, 2});
    assertThat(store().list("", null, 100))
        .extracting(StoredObject::key)
        .containsExactly("cluster/tenant/seg.seg");
    assertThat(manifestFile).hasBinaryContent(new byte[] {7});
  }

  @Test
  void shouldCreateObjectStoreDirectoriesLazilyOnFirstAccess(@TempDir final Path otherBaseDir) {
    // given
    final var config =
        new FilesystemBackupConfig.Builder().withBasePath(otherBaseDir.toString()).build();
    final var otherBackupStore = new FilesystemBackupStore(config);
    final var streamingDir = otherBaseDir.resolve(BackupStore.STREAMING_DIRECTORY_NAME);
    try {
      assertThat(streamingDir).doesNotExist();

      // when
      final var first = otherBackupStore.objectStore();
      final var second = otherBackupStore.objectStore();

      // then
      assertThat(second).isSameAs(first);
      assertThat(streamingDir.resolve(STAGING_DIRECTORY)).isDirectory();
    } finally {
      otherBackupStore.closeAsync().join();
    }
  }

  @Test
  void shouldShareTransferLimitBetweenLayeredStreamsAndBackupFiles(@TempDir final Path dir)
      throws IOException {
    // given
    final var store = new FilesystemBackupStore(new FilesystemBackupConfig(dir.toString(), 1));
    try {
      final var backup = TestBackupProvider.simpleBackup();
      store.objectStore().put("key", new byte[] {1});
      final CompletableFuture<Void> save;
      try (final var stream = store.objectStore(raw -> raw).openStream("key").orElseThrow()) {
        // when
        save = store.save(backup);

        // then
        assertThat(save)
            .failsWithin(Duration.ofSeconds(1))
            .withThrowableOfType(TimeoutException.class);
      }
      assertThat(save).succeedsWithin(Duration.ofSeconds(5));
    } finally {
      store.closeAsync().join();
    }
  }

  @Test
  void shouldListAndDeleteKeysThatLookLikeTemporaryFiles() {
    // given
    final var prefix = "temp-names/";
    store().put(prefix + "data.objectstore-tmp", new byte[] {1});
    store().put(prefix + "data.download-tmp", new byte[] {2});

    // when
    final var listed = store().list(prefix, null, 10);
    store().deletePrefix(prefix);

    // then
    assertThat(listed)
        .extracting(StoredObject::key)
        .containsExactly(prefix + "data.download-tmp", prefix + "data.objectstore-tmp");
    assertThat(store().list(prefix, null, 10)).isEmpty();
  }

  @Test
  void shouldNotListOrDeleteStagingFiles() throws IOException {
    // given
    store().put("visible/object", new byte[] {1});
    final var staged = stagingDir().resolve("in-flight.tmp");
    Files.write(staged, new byte[] {9});

    // when
    final var listed = store().list("", null, 10);
    store().deletePrefix("visible/");
    store().deletePrefix(STAGING_DIRECTORY + "/");

    // then
    assertThat(listed).extracting(StoredObject::key).doesNotContain(STAGING_DIRECTORY + "/");
    assertThat(listed).extracting(StoredObject::key).contains("visible/object");
    assertThat(staged).exists();
    assertThat(store().list(STAGING_DIRECTORY + "/", null, 10)).isEmpty();
  }

  @Test
  void shouldRejectKeysInStagingDirectory() {
    // when / then
    assertThatThrownBy(() -> store().put(STAGING_DIRECTORY + "/x", new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().put(STAGING_DIRECTORY, new byte[0]))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> store().get(STAGING_DIRECTORY + "/x"))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRemoveOnlyStaleStagingFilesOnCreation() throws IOException {
    // given
    Files.createDirectories(stagingDir());
    final var stale = stagingDir().resolve("stale.tmp");
    final var fresh = stagingDir().resolve("fresh.tmp");
    Files.write(stale, new byte[] {1});
    Files.write(fresh, new byte[] {1});
    Files.setLastModifiedTime(
        stale,
        FileTime.from(
            Instant.now().minus(FilesystemObjectStore.STALE_STAGING_AGE).minusSeconds(60)));

    // when
    new FilesystemObjectStore(objectStoreRoot());

    // then
    assertThat(stale).doesNotExist();
    assertThat(fresh).exists();
  }

  @Test
  void shouldNotLeaveTemporaryFilesAfterWrites() throws IOException {
    // given
    final var source = baseDir.resolveSibling(baseDir.getFileName() + "-source.bin");
    Files.write(source, new byte[] {1, 2});

    // when
    store().put("a/b", new byte[] {1});
    store().putFile("a/c", source);
    store().getToFile("a/b", objectStoreRoot().resolve("downloads/b.bin"));
    Files.delete(source);

    // then
    try (final var staged = Files.list(stagingDir())) {
      assertThat(staged).isEmpty();
    }
    assertThat(objectStoreRoot().resolve("downloads/b.bin")).hasBinaryContent(new byte[] {1});
  }

  @Test
  void shouldListObjectsBelowSymlinkedBasePath(@TempDir final Path otherDir) throws IOException {
    // given
    Files.createDirectories(objectStoreRoot());
    final var link = Files.createSymbolicLink(otherDir.resolve("link"), objectStoreRoot());
    final var store = new FilesystemObjectStore(link);
    store.put("a/b", new byte[] {1});
    store.put("c", new byte[] {2});

    // when
    final var listed = store.list("", null, 10);

    // then
    assertThat(listed).extracting(StoredObject::key).contains("a/b", "c");
  }

  @Test
  void shouldPruneEmptyDirectoriesSoObjectCanReplaceDeletedChildren() {
    // given
    store().put("p/a/b", new byte[] {1});

    // when
    store().delete("p/a/b");
    store().put("p/a", new byte[] {2});

    // then
    assertThat(store().get("p/a")).hasValue(new byte[] {2});
    assertThat(objectStoreRoot().resolve("p/a")).isRegularFile();
  }

  @Test
  void shouldFlushSurvivingParentOnceAfterPruningSiblingDirectories() {
    // given
    store().put("p/keep", new byte[0]);
    store().put("p/a/1", new byte[0]);
    store().put("p/b/2", new byte[0]);
    final var parent = objectStoreRoot().resolve("p");

    try (final var files = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      // when
      store().delete(List.of("p/a/1", "p/b/2"));

      // then
      files.verify(() -> FileUtil.flushDirectory(parent));
    }
  }

  @Test
  void shouldPruneEarlierDeletesWhenALaterPathFails() throws IOException {
    // given
    store().put("p/child", new byte[0]);
    final var loop = objectStoreRoot().resolve("loop");
    Files.createSymbolicLink(loop, loop);

    // when
    assertThatThrownBy(() -> store().delete(List.of("p/child", "loop")))
        .isInstanceOf(UncheckedIOException.class);

    // then
    store().put("p", new byte[] {1});
    assertThat(store().get("p")).hasValue(new byte[] {1});
  }

  @Test
  void shouldPruneEmptyDirectoriesOnDeletePrefix() {
    // given
    store().put("prune/x/1", new byte[] {1});
    store().put("prune/y/2", new byte[] {1});

    // when
    store().deletePrefix("prune/");

    // then
    assertThat(objectStoreRoot().resolve("prune")).doesNotExist();
    assertThat(stagingDir()).isDirectory();
  }

  @Test
  void shouldSkipAttributeReadsForEntriesEntirelyBeforeCursor() throws IOException {
    // given: reading attributes would fail, but even keys under a/ sort before a0
    store().put("b", new byte[0]);
    final var loop = objectStoreRoot().resolve("a");
    Files.createSymbolicLink(loop, loop);

    // when
    final var page = store().list("", "a0", 1);

    // then
    assertThat(page).extracting(StoredObject::key).containsExactly("b");
  }

  @Test
  void shouldAvoidRescanningForEveryWindowOfEmptyDirectoriesOnFirstPage() throws IOException {
    // given
    final var store = store();
    final var history = Files.createDirectory(objectStoreRoot().resolve("history"));
    for (int i = 0; i < 512; i++) {
      Files.createDirectory(history.resolve("empty-" + i));
    }
    Files.createFile(history.resolve("z.seg"));

    try (final var files = mockStatic(Files.class, CALLS_REAL_METHODS)) {
      // when
      final var page = store.list("history/", null, 1);

      // then
      assertThat(page).extracting(StoredObject::key).containsExactly("history/z.seg");
      files.verify(() -> Files.newDirectoryStream(history), atMost(4));
    }
  }

  @Test
  void shouldPageThroughThousandsOfSegmentsAcrossCandidateWindows() throws IOException {
    // given: empty directories force a refill while history/a is deferred behind history/a.seg
    final var history = Files.createDirectories(objectStoreRoot().resolve("history"));
    Files.createFile(Files.createDirectory(history.resolve("a")).resolve("keep"));
    Files.createFile(history.resolve("a.seg"));
    for (int i = 0; i < 100; i++) {
      Files.createDirectory(history.resolve("a-" + i));
    }
    final var expected = new ArrayList<>(List.of("history/a.seg", "history/a/keep"));
    for (int i = 0; i < 3000; i++) {
      final var name = "l0-" + i + ".seg";
      Files.createFile(history.resolve(name));
      expected.add("history/" + name);
    }
    expected.sort(FilesystemObjectStoreTest::compareUtf8Bytes);

    // when
    final var listed = listAllPages("history/", null, 73);

    // then
    assertThat(listed).containsExactlyElementsOf(expected);
  }

  @Test
  void shouldPageInUtf8OrderWhenDirectoryNamesPrefixOtherNames() {
    // given: directories p/a and p/a- sort as p/a/ and p/a-/, so after names continuing them with
    // a character below '/' such as p/a-b, p/a.txt, or p/a-!
    final var keys =
        List.of(
            "p/a!",
            "p/a-!",
            "p/a-/1",
            "p/a-/x/1",
            "p/a-b",
            "p/a.txt",
            "p/a/1",
            "p/a/2",
            "p/a0",
            "p/b",
            "q");
    keys.forEach(key -> store().put(key, new byte[] {1}));
    final var cursors = new ArrayList<String>(keys);
    cursors.addAll(
        List.of("p", "p/", "p/a", "p/a-", "p/a-/", "p/a-/0", "p/a/", "p/a/1/x", "p/a0z", "z"));
    cursors.add(null);
    final var prefixes = List.of("", "p", "p/", "p/a", "p/a-", "p/a-/", "p/a/", "p/a.", "p/b");

    for (final var prefix : prefixes) {
      for (final var startAfter : cursors) {
        for (final int limit : List.of(1, 2, 100)) {
          // when
          final var listed = listAllPages(prefix, startAfter, limit);

          // then
          assertThat(listed)
              .as("list('%s', '%s', %d)", prefix, startAfter, limit)
              .containsExactlyElementsOf(
                  keys.stream()
                      .filter(key -> key.startsWith(prefix))
                      .filter(key -> startAfter == null || compareUtf8Bytes(key, startAfter) > 0)
                      .sorted(FilesystemObjectStoreTest::compareUtf8Bytes)
                      .toList());
        }
      }
    }
  }

  @Test
  void shouldFailWritingObjectBelowExistingObject() {
    // given: keys map directly to paths, so p/a cannot be a file and a directory at once
    store().put("p/a", new byte[] {1});

    // when / then
    assertThatThrownBy(() -> store().put("p/a/b", new byte[] {2}))
        .isInstanceOf(UncheckedIOException.class);
    assertThat(store().get("p/a")).hasValue(new byte[] {1});
  }

  @Test
  void shouldFailDownloadWhenTargetDirectoryCannotBeCreated(@TempDir final Path targetDir)
      throws IOException {
    // given
    store().put("object", new byte[] {1});
    final var notADirectory = Files.write(targetDir.resolve("file"), new byte[0]);

    // when / then
    assertThatThrownBy(() -> store().getToFile("object", notADirectory.resolve("target")))
        .isInstanceOf(UncheckedIOException.class);
  }

  @Test
  void shouldPropagateUnreadableDirectoryInsteadOfReportingMissingObject() throws IOException {
    // given
    store().put("locked/object", new byte[] {1});
    final var locked = objectStoreRoot().resolve("locked");
    Files.setPosixFilePermissions(locked, Set.of());
    try {
      assumeThat(Files.isReadable(locked)).as("permissions are enforced").isFalse();

      // when / then
      assertThatThrownBy(() -> store().head("locked/object"))
          .isInstanceOf(UncheckedIOException.class);
      assertThatThrownBy(() -> store().list("locked/", null, 10))
          .isInstanceOf(UncheckedIOException.class);
    } finally {
      Files.setPosixFilePermissions(locked, PosixFilePermissions.fromString("rwx------"));
    }
  }

  @Test
  void shouldThrowInterruptedIOExceptionAndKeepInterruptFlag() {
    // given
    store().put("interrupted", new byte[] {1});
    Thread.currentThread().interrupt();
    try {
      // when / then
      assertThatThrownBy(() -> store().get("interrupted"))
          .isInstanceOf(UncheckedIOException.class)
          .hasCauseInstanceOf(InterruptedIOException.class);
      assertThat(Thread.currentThread().isInterrupted()).isTrue();
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void shouldThrowInterruptedIOExceptionFromInterruptedStreamRead() throws IOException {
    // given
    store().put("interrupted-stream", new byte[] {1});
    try (final var stream = store().openStream("interrupted-stream").orElseThrow()) {
      Thread.currentThread().interrupt();
      try {
        // when / then
        assertThatThrownBy(stream::read).isInstanceOf(InterruptedIOException.class);
        assertThat(Thread.currentThread().isInterrupted()).isTrue();
      } finally {
        Thread.interrupted();
      }
    }
  }

  private Path objectStoreRoot() {
    return baseDir.resolve(BackupStore.STREAMING_DIRECTORY_NAME);
  }

  private Path stagingDir() {
    return objectStoreRoot().resolve(STAGING_DIRECTORY);
  }

  private List<String> listAllPages(
      final String prefix, final @Nullable String startAfter, final int limit) {
    final var keys = new ArrayList<String>();
    var cursor = startAfter;
    List<StoredObject> page;
    do {
      page = store().list(prefix, cursor, limit);
      page.forEach(object -> keys.add(object.key()));
      cursor = page.isEmpty() ? cursor : page.getLast().key();
    } while (page.size() == limit);
    return keys;
  }

  private static int compareUtf8Bytes(final String left, final String right) {
    return Arrays.compareUnsigned(
        left.getBytes(StandardCharsets.UTF_8), right.getBytes(StandardCharsets.UTF_8));
  }
}
