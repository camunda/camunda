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
    empty.clear();

    // then
    assertThat(advanced).isFalse();
    assertThat(empty.current()).isEmpty();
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
  void shouldClearInMemoryAndOnDiskState(@TempDir final Path dir) {
    // given
    final var progress = FileUploadProgress.open(dir);
    assertThat(progress.advance(UploadedPosition.of(HISTORY_A, 10, 100, true))).isTrue();

    // when
    progress.clear();

    // then
    assertThat(progress.current()).isEmpty();
    assertThat(dir.resolve(FileUploadProgress.PROGRESS_FILE_NAME)).doesNotExist();
    assertThat(FileUploadProgress.open(dir).current()).isEmpty();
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
        "{\"version\":1,\"historyId\":\"h\",\"index\":0,\"position\":1,\"contiguous\":true}"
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

      // when / then
      for (final var op : operations) {
        switch (op) {
          case Operation.Advance(final var candidate) -> {
            final boolean changed = progress.advance(candidate);
            final Optional<UploadedPosition> nextModel = modelAdvance(expected, candidate);
            assertThat(changed).isEqualTo(!nextModel.equals(expected));
            expected = nextModel;
          }
          case Operation.Reset(final var replacement) -> {
            progress.reset(replacement);
            expected = Optional.of(replacement);
          }
          case Operation.Clear() -> {
            progress.clear();
            expected = Optional.empty();
          }
          case Operation.Reopen() -> progress = FileUploadProgress.open(dir);
        }
        assertThat(progress.current()).isEqualTo(expected);
      }
      assertThat(FileUploadProgress.open(dir).current()).isEqualTo(expected);
    } finally {
      FileUploadProgress.deleteFiles(dir);
      Files.deleteIfExists(dir);
    }
  }

  private static Optional<UploadedPosition> modelAdvance(
      final Optional<UploadedPosition> current, final UploadedPosition candidate) {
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
      effectivePos = cur.position();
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
    final Arbitrary<Operation> clearOp = Arbitraries.just(new Operation.Clear());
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

    record Clear() implements Operation {}

    record Reopen() implements Operation {}
  }
}
