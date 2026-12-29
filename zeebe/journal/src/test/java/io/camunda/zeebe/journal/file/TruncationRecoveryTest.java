/*
 * Copyright Camunda Services GmbH and/or licensed to Camunda Services GmbH under
 * one or more contributor license agreements. See the NOTICE file distributed
 * with this work for additional information regarding copyright ownership.
 * Licensed under the Camunda License 1.0. You may not use this file
 * except in compliance with the Camunda License 1.0.
 */
package io.camunda.zeebe.journal.file;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalException;
import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayDeque;
import java.util.Queue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

final class TruncationRecoveryTest {
  private @TempDir Path directory;
  private boolean failNextForce;
  private final Queue<Runnable> deletions = new ArrayDeque<>();

  @ParameterizedTest
  @CsvSource({"false, false", "true, false", "false, true", "true, true"})
  void shouldRecoverReplacementAfterFailedTruncationFlush(
      final boolean restart, final boolean compact) throws Exception {
    // given - the first segment is full and durable
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live)) {
      journal.append(factory.entry());
      journal.append(factory.entry());
      journal.flush();
      journal.deleteAfter(1);
      failNextForce = true;
      assertThatThrownBy(journal::flush).isInstanceOf(FlushException.class);

      // when - retrying the append no longer sees a conflict. The larger replacement rolls over.
      if (restart) {
        // A process restart can see dirty pages even though a power failure would lose them.
        final var crash =
            JournalCrash.capture(live.root(), live.metaStore(), directory.resolve("process"));
        try (final var afterRestart = open(crash)) {
          appendAndRecover(afterRestart, crash.metaStore(), compact);
        }
      } else {
        appendAndRecover(journal, live.metaStore(), compact);
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldNotPublishTheLastEntryHintBeforeForcingTheRetainedPrefix(final boolean reopenEmpty)
      throws Exception {
    // given - only record 1 is still valid, but the bytes of old record 3 remain past the gap
    final var factory = new TestJournalFactory(512);
    final var metrics = spy(factory.metrics());
    final var loader = new SegmentLoader(0, metrics, SegmentAllocator.defaultAllocator());
    final var live = directory.resolve("live");
    final var oldEntry = new DirectBufferWriter(BufferUtil.wrapString("a".repeat(4096)));
    final var newEntry = new DirectBufferWriter(BufferUtil.wrapString("b".repeat(4096)));
    final JournalCrash disk;
    try (final var journal = factory.journal(factory.segmentsManager(live, loader))) {
      for (int i = 0; i < 4; i++) {
        journal.append(oldEntry);
      }
      journal.flush();
      journal.deleteAfter(1);
      journal.flush();
      disk = JournalCrash.capture(live, factory.metaStore(), directory.resolve("disk"));
      if (reopenEmpty) {
        journal.deleteAfter(0);
      }
    }

    // when - write over the gap, then force a rollover before the replacements are durable
    final var active = new TestJournalFactory(512);
    try (final var journal =
            active.journal(
                active.segmentsManager(live, loader, factory.metaStore()), factory.metaStore());
        final var reader = journal.openConcurrentReader()) {
      if (reopenEmpty) {
        assertThat(journal.isEmpty()).isTrue();
        journal.append(oldEntry);
      }
      journal.append(newEntry);
      journal.append(newEntry);
      final var file = journal.getLastSegment().file().file();
      doThrow(new UncheckedIOException(new IOException("force failed")))
          .doCallRealMethod()
          .when(metrics)
          .observeSegmentFlush();
      if (reopenEmpty) {
        final var larger =
            new DirectBufferWriter(
                BufferUtil.wrapString("c".repeat(factory.maxSegmentSize() - 1024)));
        assertThatThrownBy(() -> journal.append(larger)).isInstanceOf(JournalException.class);
      } else {
        journal.append(newEntry);
        for (int i = 0; i < 3; i++) {
          reader.next();
        }
        reader.next();
        assertThatThrownBy(() -> journal.deleteAfter(3)).isInstanceOf(JournalException.class);
      }

      // Only the descriptor page reached disk. A hint pointing at 3 would skip the gap at 2.
      try (final var source = Files.newInputStream(file);
          final var target =
              Files.newOutputStream(
                  disk.root().resolve("data").resolve(file.getFileName()),
                  StandardOpenOption.WRITE)) {
        target.write(source.readNBytes(4096));
      }

      // then - the writer and a sequential reader agree on the last recoverable record
      final var restart = new TestJournalFactory(512);
      try (final var recovered =
              restart.journal(
                  restart.segmentsManager(disk.root(), restart.segmentLoader(), disk.metaStore()),
                  disk.metaStore());
          final var sequential = recovered.openReader()) {
        assertThat(recovered.getLastIndex()).isEqualTo(1);
        assertThat(sequential.next().index()).isEqualTo(1);
        assertThat(sequential.hasNext()).isFalse();
      }
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldKeepTheDeletedRecordReadableAfterSealFails(final boolean retryDelete)
      throws Exception {
    // given - a reader is still using the record when truncation fails to seal the segment
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live);
        final var reader = journal.openConcurrentReader()) {
      journal.append(factory.entry());
      journal.append(factory.entry());
      reader.next();
      final var held = reader.next();
      failNextForce = true;
      assertThatThrownBy(() -> journal.deleteAfter(1)).isInstanceOf(JournalException.class);

      // when - the replacement would fit in the original segment
      if (retryDelete) {
        journal.deleteAfter(1);
      }
      journal.append(new DirectBufferWriter(BufferUtil.wrapString("next")));

      // then
      assertThat(BufferUtil.bufferAsString(held.data())).isEqualTo("test");
      assertThat(BufferUtil.bufferAsString(reader.next().data())).isEqualTo("next");
    }
  }

  @Test
  void shouldNotLeaveAnOrphanAfterTruncatingToEmptyFollowingAFailedSeal() throws Exception {
    // given
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live)) {
      journal.append(factory.entry());
      journal.append(factory.entry());
      try (final var reader = journal.openConcurrentReader()) {
        reader.next();
        reader.next();
        failNextForce = true;
        assertThatThrownBy(() -> journal.deleteAfter(1)).isInstanceOf(JournalException.class);
      }

      // when - the failed rollover must not leave two segments starting at index 1
      journal.deleteAfter(0);
      journal.append(factory.entry());
      journal.reset(10);
      journal.append(factory.entry());
      journal.flush();
    }

    // then
    try (final var restarted = open(live)) {
      assertThat(restarted.getFirstIndex()).isEqualTo(10);
      assertThat(restarted.getLastIndex()).isEqualTo(10);
    }
  }

  @Test
  void shouldKeepTheEarliestUnreadReplacementAcrossAFailedSeal() throws Exception {
    // given - one reader has not yet seen the replacement at 2
    final var factory = new TestJournalFactory(4);
    final var metrics = spy(factory.metrics());
    final var loader = new SegmentLoader(0, metrics, SegmentAllocator.defaultAllocator());
    try (final var journal = factory.journal(factory.segmentsManager(directory, loader));
        final var first = journal.openConcurrentReader()) {
      for (int i = 0; i < 4; i++) {
        journal.append(factory.entry());
      }
      first.next();
      first.next();
      journal.deleteAfter(1);
      for (int i = 0; i < 3; i++) {
        journal.append(new DirectBufferWriter(BufferUtil.wrapString("next")));
      }

      // when - another reader requires a second rollover, which fails
      try (final var second = journal.openConcurrentReader()) {
        for (int i = 0; i < 4; i++) {
          second.next();
        }
        doThrow(new UncheckedIOException(new IOException("force failed")))
            .doCallRealMethod()
            .when(metrics)
            .observeSegmentFlush();
        assertThatThrownBy(() -> journal.deleteAfter(3)).isInstanceOf(JournalException.class);
      }

      // then
      final var replacement = first.next();
      assertThat(replacement.index()).isEqualTo(2);
      assertThat(BufferUtil.bufferAsString(replacement.data())).isEqualTo("next");
    }
  }

  @Test
  void shouldUseTheNewEmptySegmentEvenIfFlushingTheRenameFailed() throws Exception {
    // given - a reader requires a rollover and the seal fails
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live)) {
      journal.reset(10);
      journal.append(factory.entry());
      journal.append(factory.entry());
      try (final var reader = journal.openConcurrentReader()) {
        reader.next();
        reader.next();
        failNextForce = true;
        assertThatThrownBy(() -> journal.deleteAfter(10)).isInstanceOf(JournalException.class);
      }

      // when - replacing the empty segment succeeds but flushing the rename fails
      final var old = journal.getLastSegment();
      doAnswer(
              call -> {
                call.callRealMethod();
                throw new JournalException("failed to persist rename");
              })
          .when(old)
          .delete();
      assertThatThrownBy(() -> journal.deleteAfter(9)).isInstanceOf(JournalException.class);
      journal.deleteAfter(9);

      // then
      assertThat(journal.append(factory.entry()).index()).isEqualTo(10);
    }
  }

  @Test
  void shouldReattachAReaderWhenRetryingAnEmptyRollover() throws Exception {
    // given - replacing the empty segment fails before deleting the old one
    final var factory = new TestJournalFactory(2);
    final var loader = spy(factory.segmentLoader());
    try (final var journal = factory.journal(factory.segmentsManager(directory, loader));
        final var reader = journal.openConcurrentReader()) {
      journal.append(factory.entry());
      reader.next();
      doThrow(new JournalException("allocation failed"))
          .doCallRealMethod()
          .when(loader)
          .createSegment(any(), any(), anyLong(), any());
      assertThatThrownBy(() -> journal.deleteAfter(0)).isInstanceOf(JournalException.class);
      assertThat(reader.hasNext()).isFalse();

      // when - the append retries the replacement
      journal.append(factory.entry());

      // then - the reader attaches to the replacement
      assertThat(reader.hasNext()).isTrue();
      assertThat(reader.next().index()).isEqualTo(1);
    }
  }

  @Test
  void shouldStillRequireAnExplicitSeekAfterResetWithAPendingRewind() throws Exception {
    // given
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live);
        final var reader = journal.openConcurrentReader()) {
      journal.append(factory.entry());
      journal.append(factory.entry());
      reader.next();
      reader.next();
      failNextForce = true;
      assertThatThrownBy(() -> journal.deleteAfter(1)).isInstanceOf(JournalException.class);

      // when
      journal.reset(10);
      journal.append(factory.entry());

      // then
      assertThat(reader.hasNext()).isFalse();
      reader.seekToFirst();
      assertThat(reader.next().index()).isEqualTo(10);
    }
  }

  @Test
  void shouldRetryTheForceBeforeRollingOver() throws Exception {
    // given - the truncation is still unflushed
    final var factory = new TestJournalFactory(2);
    final var live = new JournalCrash(directory.resolve("live"), factory.metaStore());
    try (final var journal = open(live)) {
      journal.append(factory.entry());
      journal.append(factory.entry());
      journal.flush();
      journal.deleteAfter(1);

      // when - even the force at rollover fails
      failNextForce = true;
      final var replacement = new DirectBufferWriter(BufferUtil.wrapString("replacement"));
      assertThatThrownBy(() -> journal.append(replacement))
          .isInstanceOf(JournalException.class)
          .hasCauseInstanceOf(FlushException.class);

      // then - a retry must force the deletion again before switching to a new segment
      assertThat(journal.getLastSegment().index()).isEqualTo(1);
      appendAndRecover(journal, live.metaStore(), false);
    }
  }

  private SegmentedJournal open(final JournalCrash state) throws IOException {
    final var disk = directory.resolve("disk");
    Files.createDirectories(disk.resolve("data"));
    final var factory = new TestJournalFactory(2);
    final var loader = spy(factory.segmentLoader());
    final Answer<Segment> trackForces = call -> trackForces((Segment) call.callRealMethod(), disk);
    doAnswer(trackForces).when(loader).createSegment(any(), any(), anyLong(), any());
    doAnswer(trackForces).when(loader).loadExistingSegment(any(), anyLong(), any());
    return factory.journal(
        factory.segmentsManager(state.root(), loader, state.metaStore(), "journal", deletions::add),
        state.metaStore());
  }

  private void appendAndRecover(
      final SegmentedJournal journal, final JournalMetaStore store, final boolean compact)
      throws FlushException {
    assertThat(journal.getLastIndex()).isEqualTo(1);
    journal.append(new DirectBufferWriter(BufferUtil.wrapString("replacement")));
    assertThat(journal.getLastSegment().index()).isEqualTo(2);
    try {
      if (compact) {
        // A compacted segment leaves the flush set before its queued deletion reaches disk.
        assertThat(journal.deleteUntil(2)).isTrue();
        assertThat(deletions).isNotEmpty();
      }
      journal.flush();
      assertThat(store.loadLastFlushedIndex()).isEqualTo(2);
    } finally {
      deletions.forEach(Runnable::run);
    }
    final var persisted = JournalCrash.copyOf(store);

    // then - lose every unforced write before the live journal closes and flushes again
    final var factory = new TestJournalFactory(2);
    try (final var recovered =
            factory.journal(
                factory.directSegmentsManager(
                    directory.resolve("disk"), factory.segmentLoader(), persisted),
                persisted);
        final var reader = recovered.openReader()) {
      assertThat(BufferUtil.bufferAsString(reader.next().data())).isEqualTo("test");
      assertThat(BufferUtil.bufferAsString(reader.next().data())).isEqualTo("replacement");
      assertThat(reader.hasNext()).isFalse();
      assertThat(recovered.append(factory.entry()).index()).isEqualTo(3);
      recovered.flush();
    }
  }

  private Segment trackForces(final Segment real, final Path disk) throws FlushException {
    // These cases only roll over once, without readers. The original segment's descriptor is
    // already reset, so only full-segment forces change the durable records.
    final var segment = spy(real);
    doAnswer(
            call -> {
              if (failNextForce) {
                failNextForce = false;
                throw new FlushException(new IOException("Failed to force segment"));
              }
              call.callRealMethod();
              final var file = segment.file().file();
              Files.copy(
                  file,
                  disk.resolve("data").resolve(file.getFileName()),
                  StandardCopyOption.REPLACE_EXISTING);
              return null;
            })
        .when(segment)
        .flush();
    return segment;
  }
}
