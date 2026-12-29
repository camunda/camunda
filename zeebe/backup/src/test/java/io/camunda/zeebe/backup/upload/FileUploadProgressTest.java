/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.backup.upload;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.Combinators;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

final class FileUploadProgressTest {

  private static final String HISTORY_A = "hist-a";
  private static final String HISTORY_B = "hist-b";

  @Test
  void shouldStartEmptyWhenNoFileExists(@TempDir final Path dir) {
    // when
    final var progress = FileUploadProgress.open(dir);

    // then
    assertThat(progress.current()).isEmpty();
  }

  @Test
  void shouldPersistAcrossReopen(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var first = UploadedPosition.of(HISTORY_A, 10, 42, true);

    // when
    final boolean advanced = progress.advance(first);
    final var reopened = FileUploadProgress.open(dir);

    // then
    assertThat(advanced).isTrue();
    assertThat(progress.current()).contains(first);
    assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).isRegularFile();
    assertThat(dir.resolve(FileUploadProgress.TEMP_FILE_NAME)).doesNotExist();
    assertThat(reopened.current()).contains(first);
  }

  @Test
  void shouldPersistWithoutRecordsAcrossReopen(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var configOnly = UploadedPosition.withoutRecords(HISTORY_A, 1, true);

    // when
    final boolean advanced = progress.advance(configOnly);
    final var reopened = FileUploadProgress.open(dir);

    // then
    assertThat(advanced).isTrue();
    assertThat(reopened.current()).contains(configOnly);
  }

  @Test
  void shouldAdvanceMonotonicallyIgnoringStaleOrEqualIndex(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var p1 = UploadedPosition.of(HISTORY_A, 10, 100, true);
    final var p2 = UploadedPosition.of(HISTORY_A, 20, 250, false);

    // when / then
    assertThat(progress.advance(p1)).isTrue();
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 10, 101, false))).isFalse();
    assertThat(progress.current()).contains(p1);
    assertThat(FileUploadProgress.open(dir).current()).contains(p1);
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 5, 50, false))).isFalse();
    assertThat(progress.current()).contains(p1);
    assertThat(FileUploadProgress.open(dir).current()).contains(p1);
    assertThat(progress.advance(p2)).isTrue();
    assertThat(progress.current()).contains(p2);
    assertThat(FileUploadProgress.open(dir).current()).contains(p2);
  }

  @Test
  void shouldIgnoreMismatchedHistoryIdOnAdvance(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var p1 = UploadedPosition.of(HISTORY_A, 10, 100, true);
    assertThat(progress.advance(p1)).isTrue();

    // when
    final boolean advanced = progress.advance(UploadedPosition.of(HISTORY_B, 999, 9999, true));

    // then
    assertThat(advanced).isFalse();
    assertThat(progress.current()).contains(p1);
    assertThat(FileUploadProgress.open(dir).current()).contains(p1);
  }

  @Test
  void shouldPreservePreviousPositionWhenAdvancingAcrossNonRecordEntries(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 10, 100, true))).isTrue();

    // when
    final boolean advanced =
        progress.advance(UploadedPosition.withoutRecords(HISTORY_A, 11, false));

    // then
    final var expected = UploadedPosition.of(HISTORY_A, 11, 100, false);
    assertThat(advanced).isTrue();
    assertThat(progress.current()).contains(expected);
    assertThat(FileUploadProgress.open(dir).current()).contains(expected);
  }

  @Test
  void shouldNotCarryDiskPositionAcrossRecordlessAdvance(@TempDir final Path dir) {
    // given
    FileUploadProgress.open(dir).advance(UploadedPosition.of(HISTORY_A, 5, 100, true));
    final var progress = FileUploadProgress.open(dir);
    final var recordless = UploadedPosition.withoutRecords(HISTORY_A, 7, true);

    // when
    progress.advance(recordless);

    // then
    assertThat(progress.verified()).contains(recordless);
  }

  @Test
  void shouldIgnoreRegressedExplicitPosition(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var p1 = UploadedPosition.of(HISTORY_A, 10, 100, true);
    assertThat(progress.advance(p1)).isTrue();

    // when - regressed position is ignored without mutating memory or disk; equal position at
    // higher index advances
    final boolean regressed = progress.advance(UploadedPosition.of(HISTORY_A, 11, 99, false));
    assertThat(regressed).isFalse();
    assertThat(progress.current()).contains(p1);
    assertThat(FileUploadProgress.open(dir).current()).contains(p1);

    final var samePosHigherIndex = UploadedPosition.of(HISTORY_A, 11, 100, false);
    final boolean monotonic = progress.advance(samePosHigherIndex);

    // then
    assertThat(monotonic).isTrue();
    assertThat(progress.current()).contains(samePosHigherIndex);
    assertThat(FileUploadProgress.open(dir).current()).contains(samePosHigherIndex);
  }

  @Test
  void shouldTreatEmptyUploadProgressAsNoOp() {
    // given
    final var empty = UploadProgress.empty();

    // when
    final boolean advanced = empty.advance(UploadedPosition.of(HISTORY_A, 1, 1, true));
    empty.reset(UploadedPosition.of(HISTORY_A, 2, 2, true));
    empty.clearAt(5L);
    empty.applyReplicated(UploadedPosition.of(HISTORY_A, 3, 3, true), 7L);
    final boolean advancedIfCleared =
        empty.advanceIfClearedAt(
            UploadedPosition.of(HISTORY_A, 4, 4, true), UploadProgress.NO_CLEAR_POSITION, 0L);
    final boolean resetIfCleared =
        empty.resetIfClearedAt(
            UploadedPosition.of(HISTORY_A, 5, 5, true), UploadProgress.NO_CLEAR_POSITION, 0L);
    final boolean clearedOtherHistory =
        empty.clearIfMismatchedHistoryAndClearedAt(HISTORY_B, UploadProgress.NO_CLEAR_POSITION, 0L);

    // then
    assertThat(advanced).isFalse();
    assertThat(advancedIfCleared).isFalse();
    assertThat(resetIfCleared).isFalse();
    assertThat(clearedOtherHistory).isFalse();
    assertThat(empty.current()).isEmpty();
    assertThat(empty.clearedAtPosition()).isEqualTo(UploadProgress.NO_CLEAR_POSITION);
  }

  @Test
  void shouldAdvanceAndResetOnlyWhileClearedAtPositionIsUnchanged(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    progress.clearAt(500L);
    final var first = UploadedPosition.of(HISTORY_A, 1, 10, true);
    final var forked = UploadedPosition.of(HISTORY_B, 2, 20, false);

    // when / then - an outdated expected clear is rejected, the current one accepted
    assertThat(progress.advanceIfClearedAt(first, 400L, 0L)).isFalse();
    assertThat(progress.current()).isEmpty();
    assertThat(progress.advanceIfClearedAt(first, 500L, 0L)).isTrue();
    assertThat(progress.current()).contains(first);
    assertThat(progress.resetIfClearedAt(forked, UploadProgress.NO_CLEAR_POSITION, 0L)).isFalse();
    assertThat(progress.current()).contains(first);
    assertThat(progress.resetIfClearedAt(forked, 500L, 0L)).isTrue();
    assertThat(progress.current()).contains(forked);

    // then
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).contains(forked);
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldFenceAllWritesAfterTermEnds(final boolean newGeneration, @TempDir final Path dir) {
    // given
    final var live = new AtomicBoolean(true);
    final var progress = FileUploadProgress.open(dir);
    progress.beginTerm(live::get);
    final long generation = progress.generation();
    final long clear = progress.clearedAtPosition();
    final var hint = UploadedPosition.of(HISTORY_A, 1, 10, true);
    progress.advance(hint);
    assertThat(progress.verified()).contains(hint);

    // when - the term can expire before the next role transition
    if (newGeneration) {
      progress.beginTerm(() -> true);
    } else {
      live.set(false);
    }

    // then
    assertThat(progress.verified()).isEmpty();
    assertThat(progress.current()).contains(hint);
    final var next = UploadedPosition.of(HISTORY_A, 2, 20, true);
    assertThat(progress.advanceIfClearedAt(next, clear, generation)).isFalse();
    assertThat(progress.resetIfClearedAt(next, clear, generation)).isFalse();
    assertThat(progress.clearIfMismatchedHistoryAndClearedAt(HISTORY_B, clear, generation))
        .isFalse();
    assertThat(progress.verified()).isEmpty();
    assertThat(progress.current()).contains(hint);
    assertThat(FileUploadProgress.open(dir).current()).contains(hint);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldFenceStalledWriteWithoutWaitingForFsync(
      final boolean newLeaderIsLocal, @TempDir final Path dir) throws Exception {
    // given - stall the second write after it passed the generation and clear checks
    final var forcing = new CountDownLatch(1);
    final var release = new CountDownLatch(1);
    final var durability =
        new FileUploadProgress.Durability() {
          private int writes;

          @Override
          public void forceFile(final FileChannel channel) throws IOException {
            if (++writes == 2) {
              forcing.countDown();
              try {
                assertThat(release.await(15, TimeUnit.SECONDS)).isTrue();
              } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException(e);
              }
            }
            channel.force(true);
          }

          @Override
          public void flushDirectory(final Path directory) {}
        };
    final var progress = FileUploadProgress.open(dir, durability);
    final var first = UploadedPosition.of(HISTORY_A, 10, 100, true);
    final var late = UploadedPosition.of(HISTORY_A, 20, 200, true);
    progress.advance(first);
    final long generation = progress.generation();
    final long clear = progress.clearedAtPosition();
    try (final var executor = Executors.newFixedThreadPool(2)) {
      final var writer =
          executor.submit(() -> progress.advanceIfClearedAt(late, clear, generation));
      try {
        assertThat(forcing.await(5, TimeUnit.SECONDS)).isTrue();
        assertThat(progress.verified()).contains(first);

        // when - the transition must fence the writer even while it holds the persistence lock
        executor.submit(() -> progress.beginTerm(() -> true)).get(5, TimeUnit.SECONDS);
        assertThat(progress.generation()).isEqualTo(generation + 1);
        assertThat(progress.verified()).isEmpty();
      } finally {
        release.countDown();
      }

      // then - the late completion is only a hint for the new term
      assertThat(writer.get(5, TimeUnit.SECONDS)).isFalse();
      assertThat(progress.current()).contains(late);
      assertThat(progress.verified()).isEmpty();
    }

    if (newLeaderIsLocal) {
      final var recordless = UploadedPosition.withoutRecords(HISTORY_A, 21, true);
      assertThat(progress.advanceIfClearedAt(recordless, clear, progress.generation())).isTrue();
      assertThat(progress.verified()).contains(recordless);
    } else {
      final var lower = UploadedPosition.of(HISTORY_A, 5, 50, true);
      progress.applyReplicated(lower, clear);
      assertThat(progress.verified()).contains(lower);
    }
  }

  @Test
  void shouldNotRecordProgressUploadedBeforeConcurrentClear(@TempDir final Path dir) {
    // given - the uploader read the clear position before uploading, then a clear ran
    final var progress = FileUploadProgress.open(dir);
    final long clearBeforeUpload = progress.clearedAtPosition();
    progress.advance(UploadedPosition.of(HISTORY_A, 1, 10, true));
    progress.clearAt(600L);

    // when
    final boolean advanced =
        progress.advanceIfClearedAt(
            UploadedPosition.of(HISTORY_A, 2, 20, true), clearBeforeUpload, 0L);
    final boolean reset =
        progress.resetIfClearedAt(
            UploadedPosition.of(HISTORY_A, 3, 30, true), clearBeforeUpload, 0L);

    // then
    assertThat(advanced).isFalse();
    assertThat(reset).isFalse();
    assertThat(progress.current()).isEmpty();
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).isEmpty();
    assertThat(reopened.clearedAtPosition()).isEqualTo(600L);
  }

  @Test
  void shouldDropOnlyProgressOfAnotherHistoryAtUnchangedClearedAtPosition(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    progress.clearAt(500L);
    final var historyA = UploadedPosition.of(HISTORY_A, 7, 70, true);
    progress.advance(historyA);

    // when / then - progress of the active history or after another clear is kept
    assertThat(progress.clearIfMismatchedHistoryAndClearedAt(HISTORY_A, 500L, 0L)).isFalse();
    assertThat(progress.clearIfMismatchedHistoryAndClearedAt(HISTORY_B, 400L, 0L)).isFalse();
    assertThat(progress.current()).contains(historyA);

    // when / then - progress of another history is dropped, keeping the clear position
    assertThat(progress.clearIfMismatchedHistoryAndClearedAt(HISTORY_B, 500L, 0L)).isTrue();
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    assertThat(progress.clearIfMismatchedHistoryAndClearedAt(HISTORY_B, 500L, 0L)).isFalse();
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).isEmpty();
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldAllowResetToNewHistory(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 100, 500, true))).isTrue();
    final var forked = UploadedPosition.of(HISTORY_B, 1, 1, false);

    // when
    progress.reset(forked);

    // then
    assertThat(progress.current()).contains(forked);
    assertThat(FileUploadProgress.open(dir).current()).contains(forked);
  }

  @Test
  void shouldClearAtNewerPositionInMemoryAndOnDisk(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    assertThat(progress.clearedAtPosition()).isEqualTo(UploadProgress.NO_CLEAR_POSITION);
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 10, 100, true))).isTrue();

    // when
    progress.clearAt(900L);

    // then
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(900L);
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).isEmpty();
    assertThat(reopened.clearedAtPosition()).isEqualTo(900L);
  }

  @Test
  void shouldIgnoreClearAtNotNewerThanClearedAtPosition(@TempDir final Path dir) {
    // given - post-clear segments re-uploaded from index 1 after the clear at 500
    final var progress = FileUploadProgress.open(dir);
    progress.clearAt(500L);
    final var postClear = UploadedPosition.of(HISTORY_B, 1, 100, true);
    assertThat(progress.advance(postClear)).isTrue();

    // when - the same or an older clear is replayed
    progress.clearAt(500L);
    progress.clearAt(300L);

    // then
    assertThat(progress.current()).contains(postClear);
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).contains(postClear);
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldKeepClearedAtPositionAcrossAdvanceAndReset(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    progress.clearAt(500L);

    // when
    progress.advance(UploadedPosition.of(HISTORY_A, 1, 10, true));
    final var forked = UploadedPosition.of(HISTORY_B, 2, 20, false);
    progress.reset(forked);

    // then
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).contains(forked);
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldApplyReplicatedProgressByClearedAtPositionAndHistory(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    final var initial = UploadedPosition.of(HISTORY_A, 10, 100, true);
    progress.applyReplicated(initial, UploadProgress.NO_CLEAR_POSITION);
    assertThat(progress.current()).contains(initial);

    // when / then - same clear and history advances monotonically
    progress.applyReplicated(UploadedPosition.of(HISTORY_A, 5, 50, true), -1L);
    assertThat(progress.current()).contains(initial);
    final var advanced = UploadedPosition.of(HISTORY_A, 20, 200, true);
    progress.applyReplicated(advanced, -1L);
    assertThat(progress.current()).contains(advanced);

    // when / then - new history with the same clear replaces progress
    final var forked = UploadedPosition.of(HISTORY_B, 3, 30, false);
    progress.applyReplicated(forked, -1L);
    assertThat(progress.current()).contains(forked);

    // when / then - newer clear replaces progress even with same history and lower index
    final var afterClear = UploadedPosition.of(HISTORY_B, 1, 5, true);
    progress.applyReplicated(afterClear, 500L);
    assertThat(progress.current()).contains(afterClear);
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);

    // when / then - older clear is ignored
    progress.applyReplicated(UploadedPosition.of(HISTORY_A, 99, 999, true), 400L);
    assertThat(progress.current()).contains(afterClear);
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).contains(afterClear);
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldNotResurrectPreClearProgressUnderConcurrentClearAndAdvance(@TempDir final Path dir)
      throws Exception {
    // given - a local writer advancing pre-clear history A while a clear and post-clear history B
    // replication race against it
    final var progress = FileUploadProgress.open(dir);
    progress.advance(UploadedPosition.of(HISTORY_A, 1, 1, true));
    final var start = new CountDownLatch(1);
    final var error = new AtomicReference<Throwable>();

    // when
    try (final var executor = Executors.newFixedThreadPool(2)) {
      executor.submit(
          () -> {
            try {
              start.await();
              for (long i = 2; i < 200; i++) {
                progress.advance(UploadedPosition.of(HISTORY_A, i, i, true));
              }
            } catch (final Throwable t) {
              error.compareAndSet(null, t);
            }
          });
      executor.submit(
          () -> {
            try {
              start.await();
              progress.clearAt(500L);
              for (long i = 1000; i < 1010; i++) {
                progress.applyReplicated(UploadedPosition.of(HISTORY_B, i, i, true), 500L);
              }
            } catch (final Throwable t) {
              error.compareAndSet(null, t);
            }
          });
      start.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }

    // then - the clear is never lost and only post-clear history B progress survives on disk
    assertThat(error.get()).isNull();
    final var expected = UploadedPosition.of(HISTORY_B, 1009, 1009, true);
    assertThat(progress.current()).contains(expected);
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    final var reopened = FileUploadProgress.open(dir);
    assertThat(reopened.current()).contains(expected);
    assertThat(reopened.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldReadFilesWithoutClearedAtPositionAsNeverCleared(@TempDir final Path dir)
      throws IOException {
    // given - a file written before clearedAtPosition existed
    Files.writeString(
        dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME),
        "{\"version\":1,\"historyId\":\"hist-a\",\"index\":7,\"position\":77,\"contiguous\":true}");

    // when
    final var progress = FileUploadProgress.open(dir);

    // then
    assertThat(progress.current()).contains(UploadedPosition.of(HISTORY_A, 7, 77, true));
    assertThat(progress.clearedAtPosition()).isEqualTo(UploadProgress.NO_CLEAR_POSITION);
  }

  @Test
  void shouldForceTempFileBeforeAtomicRenameOnPersist(@TempDir final Path dir) {
    // given
    final var events = new ArrayList<String>();
    final var durability =
        new FileUploadProgress.Durability() {
          @Override
          public void forceFile(final FileChannel channel) throws IOException {
            assertThat(dir.resolve(FileUploadProgress.TEMP_FILE_NAME)).isRegularFile();
            assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).doesNotExist();
            events.add("force");
            channel.force(true);
          }

          @Override
          public void flushDirectory(final Path directory) {
            events.add("flushDir");
          }
        };
    final var progress = FileUploadProgress.open(dir, durability);

    // when
    final boolean advanced = progress.advance(UploadedPosition.of(HISTORY_A, 10, 100, true));

    // then
    assertThat(advanced).isTrue();
    assertThat(events).containsExactly("force");
    assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).isRegularFile();
    assertThat(dir.resolve(FileUploadProgress.TEMP_FILE_NAME)).doesNotExist();
  }

  @Test
  void shouldRemoveTempFileAndFailWhenForcingTempFileFails(@TempDir final Path dir) {
    // given
    final var durability =
        new FileUploadProgress.Durability() {
          @Override
          public void forceFile(final FileChannel channel) throws IOException {
            throw new IOException("force failed");
          }

          @Override
          public void flushDirectory(final Path directory) {}
        };
    final var progress = FileUploadProgress.open(dir, durability);

    // when / then
    assertThatThrownBy(() -> progress.advance(UploadedPosition.of(HISTORY_A, 10, 100, true)))
        .isInstanceOf(UncheckedIOException.class)
        .hasRootCauseMessage("force failed");
    assertThat(dir.resolve(FileUploadProgress.TEMP_FILE_NAME)).doesNotExist();
    assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).doesNotExist();
    assertThat(progress.current()).isEmpty();
  }

  @Test
  void shouldFlushDirectoryOnlyWhenDeletingExistingProgressFiles(@TempDir final Path dir)
      throws IOException {
    // given
    final var flushes = new AtomicInteger();
    final var durability =
        new FileUploadProgress.Durability() {
          @Override
          public void forceFile(final FileChannel channel) throws IOException {
            channel.force(true);
          }

          @Override
          public void flushDirectory(final Path directory) {
            assertThat(directory).isEqualTo(dir);
            flushes.incrementAndGet();
          }
        };

    // when / then - nothing present -> no directory flush
    FileUploadProgress.deleteFiles(dir, durability);
    assertThat(flushes.get()).isZero();

    // when / then - only main file present -> flushes directory
    Files.writeString(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME), "{}");
    FileUploadProgress.deleteFiles(dir, durability);
    assertThat(flushes.get()).isEqualTo(1);
    assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).doesNotExist();

    // when / then - only temp file present -> flushes directory
    Files.writeString(dir.resolve(FileUploadProgress.TEMP_FILE_NAME), "{}");
    FileUploadProgress.deleteFiles(dir, durability);
    assertThat(flushes.get()).isEqualTo(2);
    assertThat(dir.resolve(FileUploadProgress.TEMP_FILE_NAME)).doesNotExist();
  }

  @Test
  void shouldCleanUpLeftoverTempFileOnOpen(@TempDir final Path dir) throws IOException {
    // given
    final var tmp = dir.resolve(FileUploadProgress.TEMP_FILE_NAME);
    Files.writeString(tmp, "{truncated");

    // when
    final var progress = FileUploadProgress.open(dir);

    // then
    assertThat(progress.current()).isEmpty();
    assertThat(tmp).doesNotExist();
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "{not-valid-json",
        "{\"version\":99,\"historyId\":\"h\",\"index\":1,\"position\":1,\"contiguous\":true}",
        "{\"version\":1,\"historyId\":\" \",\"index\":1,\"position\":1,\"contiguous\":true}",
        "{\"version\":1,\"historyId\":\"h\",\"index\":0,\"position\":1,\"contiguous\":true}",
        "{\"version\":1,\"index\":1,\"clearedAtPosition\":5}",
        "{\"version\":1,\"clearedAtPosition\":-2}"
      })
  void shouldRecoverAsEmptyWhenProgressFileIsInvalid(final String content, @TempDir final Path dir)
      throws IOException {
    // given
    Files.writeString(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME), content);

    // when
    final var progress = FileUploadProgress.open(dir);
    final var valid = UploadedPosition.of(HISTORY_A, 5, 50, true);

    // then - starts empty and overwrites corrupt file cleanly on next advance
    assertThat(progress.current()).isEmpty();
    assertThat(progress.advance(valid)).isTrue();
    assertThat(FileUploadProgress.open(dir).current()).contains(valid);
  }

  @Test
  void shouldIgnoreUnknownFieldsForForwardCompatibility(@TempDir final Path dir)
      throws IOException {
    // given
    final var file = dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME);
    Files.writeString(
        file,
        "{\"version\":1,\"historyId\":\"hist-a\",\"index\":7,\"position\":77,\"contiguous\":true,\"futureField\":\"ok\"}");

    // when
    final var current = FileUploadProgress.open(dir).current();

    // then
    assertThat(current).contains(UploadedPosition.of(HISTORY_A, 7, 77, true));
  }

  @Test
  void shouldDeleteFilesToleratingMissingDirectory(@TempDir final Path dir) {
    // given
    final var missing = dir.resolve("does-not-exist");

    // when
    FileUploadProgress.deleteFiles(missing);

    // then
    assertThat(missing).doesNotExist();
  }

  @Test
  void shouldRejectInvalidUploadedPositionArguments() {
    // when / then
    assertThatThrownBy(() -> UploadedPosition.of(" ", 1, 1, true))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> UploadedPosition.of(HISTORY_A, 0, 1, true))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> UploadedPosition.of(HISTORY_A, 1, 0, true))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void shouldRemainMonotonicUnderConcurrentUpdates(@TempDir final Path dir) throws Exception {
    // given
    final var progress = FileUploadProgress.open(dir);
    final int writers = 4;
    final int iterations = 25;
    final var start = new CountDownLatch(1);
    final var error = new AtomicReference<Throwable>();

    // when
    try (final var executor = Executors.newFixedThreadPool(writers + 1)) {
      for (int w = 0; w < writers; w++) {
        final int offset = w;
        executor.submit(
            () -> {
              try {
                start.await();
                for (int i = 1; i <= iterations; i++) {
                  final long idx = i * 10L + offset;
                  progress.advance(UploadedPosition.of(HISTORY_A, idx, idx * 2, i % 2 == 0));
                }
              } catch (final Throwable t) {
                error.compareAndSet(null, t);
              }
            });
      }
      executor.submit(
          () -> {
            try {
              start.await();
              long lastSeenIndex = 0;
              for (int i = 0; i < 200; i++) {
                final var current = progress.current();
                if (current.isPresent()) {
                  assertThat(current.get().index()).isGreaterThanOrEqualTo(lastSeenIndex);
                  lastSeenIndex = current.get().index();
                }
              }
            } catch (final Throwable t) {
              error.compareAndSet(null, t);
            }
          });

      start.countDown();
      executor.shutdown();
      assertThat(executor.awaitTermination(15, TimeUnit.SECONDS)).isTrue();
    }

    // then
    assertThat(error.get()).isNull();
    final long expectedMaxIndex = iterations * 10L + (writers - 1);
    assertThat(progress.current()).isPresent();
    assertThat(progress.current().get().index()).isEqualTo(expectedMaxIndex);
    assertThat(FileUploadProgress.open(dir).current()).isEqualTo(progress.current());
  }

  @Property(tries = 40)
  void shouldPreserveModelAndDurabilityAcrossArbitraryOperations(
      @ForAll("operations") final List<Operation> operations) throws IOException {
    // given
    final Path dir = Files.createTempDirectory("upload-progress-prop");
    try {
      FileUploadProgress progress = FileUploadProgress.open(dir);
      Optional<UploadedPosition> expected = Optional.empty();
      long expectedClearedAt = UploadProgress.NO_CLEAR_POSITION;
      boolean verified = false;

      // when / then
      for (final var op : operations) {
        switch (op) {
          case Operation.Advance(final var candidate) -> {
            final boolean changed = progress.advance(candidate);
            final Optional<UploadedPosition> nextModel =
                modelAdvance(expected, candidate, verified);
            assertThat(changed).isEqualTo(!nextModel.equals(expected));
            verified |= changed;
            expected = nextModel;
          }
          case Operation.Reset(final var replacement) -> {
            progress.reset(replacement);
            expected = Optional.of(replacement);
            verified = true;
          }
          case Operation.ClearAt(final long clearPosition) -> {
            progress.clearAt(clearPosition);
            if (clearPosition > expectedClearedAt) {
              expected = Optional.empty();
              verified = false;
              expectedClearedAt = clearPosition;
            }
          }
          case Operation.Reopen() -> {
            progress = FileUploadProgress.open(dir);
            verified = false;
          }
        }
        assertThat(progress.current()).isEqualTo(expected);
        assertThat(progress.verified()).isEqualTo(verified ? expected : Optional.empty());
        assertThat(progress.clearedAtPosition()).isEqualTo(expectedClearedAt);
      }
      final var reopened = FileUploadProgress.open(dir);
      assertThat(reopened.current()).isEqualTo(expected);
      assertThat(reopened.clearedAtPosition()).isEqualTo(expectedClearedAt);
    } finally {
      FileUploadProgress.deleteFiles(dir);
      Files.deleteIfExists(dir);
    }
  }

  private static Optional<UploadedPosition> modelAdvance(
      final Optional<UploadedPosition> current,
      final UploadedPosition candidate,
      final boolean verified) {
    if (current.isEmpty()) {
      return Optional.of(candidate);
    }
    final var cur = current.get();
    if (!cur.historyId().equals(candidate.historyId()) || candidate.index() <= cur.index()) {
      return current;
    }
    final OptionalLong effectivePos;
    if (candidate.position().isPresent()) {
      if (cur.position().isPresent()
          && candidate.position().getAsLong() < cur.position().getAsLong()) {
        return current;
      }
      effectivePos = candidate.position();
    } else {
      effectivePos = verified ? cur.position() : OptionalLong.empty();
    }
    return Optional.of(
        new UploadedPosition(
            candidate.historyId(), candidate.index(), effectivePos, candidate.contiguous()));
  }

  @Provide
  Arbitrary<List<Operation>> operations() {
    final var histories = Arbitraries.of(HISTORY_A, HISTORY_B);
    final var indices = Arbitraries.longs().between(1L, 50L);
    final var positions =
        Arbitraries.longs()
            .between(1L, 500L)
            .injectNull(0.25)
            .map(v -> v == null ? OptionalLong.empty() : OptionalLong.of(v));
    final var contiguous = Arbitraries.of(true, false);
    final var uploaded =
        Combinators.combine(histories, indices, positions, contiguous).as(UploadedPosition::new);

    final Arbitrary<Operation> advanceOp = uploaded.map(Operation.Advance::new);
    final Arbitrary<Operation> resetOp = uploaded.map(Operation.Reset::new);
    final Arbitrary<Operation> clearOp =
        Arbitraries.longs().between(-1L, 500L).map(Operation.ClearAt::new);
    final Arbitrary<Operation> reopenOp = Arbitraries.just(new Operation.Reopen());

    return Arbitraries.frequencyOf(
            net.jqwik.api.Tuple.of(6, advanceOp),
            net.jqwik.api.Tuple.of(1, resetOp),
            net.jqwik.api.Tuple.of(1, clearOp),
            net.jqwik.api.Tuple.of(2, reopenOp))
        .list()
        .ofMinSize(1)
        .ofMaxSize(25);
  }

  sealed interface Operation {
    record Advance(UploadedPosition position) implements Operation {}

    record Reset(UploadedPosition position) implements Operation {}

    record ClearAt(long clearPosition) implements Operation {}

    record Reopen() implements Operation {}
  }
}
