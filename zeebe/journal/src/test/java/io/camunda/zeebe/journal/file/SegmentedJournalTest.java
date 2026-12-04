/*
 * Copyright © 2017 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.journal.file;

import static io.camunda.zeebe.journal.file.SegmentedJournal.ASQN_IGNORE;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.AssertionsForClassTypes.assertThatThrownBy;
import static org.assertj.core.api.AssertionsForClassTypes.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.spy;

import com.google.common.util.concurrent.Uninterruptibles;
import io.camunda.zeebe.journal.CheckedJournalException.FlushException;
import io.camunda.zeebe.journal.JournalException.InvalidAsqn;
import io.camunda.zeebe.journal.JournalException.OutOfDiskSpace;
import io.camunda.zeebe.journal.JournalException.SyncFailed;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.journal.record.PersistedJournalRecord;
import io.camunda.zeebe.journal.record.RecordData;
import io.camunda.zeebe.journal.util.MockJournalMetastore;
import io.camunda.zeebe.journal.util.PosixPathAssert;
import io.camunda.zeebe.util.CheckedRunnable;
import io.camunda.zeebe.util.FileUtil;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.camunda.zeebe.util.buffer.DirectBufferWriter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteOrder;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileChannel.MapMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Queue;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Phaser;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.IntPredicate;
import org.agrona.CloseHelper;
import org.agrona.concurrent.UnsafeBuffer;
import org.assertj.core.api.Assertions;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

@SuppressWarnings("resource")
class SegmentedJournalTest {
  private static final String JOURNAL_NAME = "journal";

  private TestJournalFactory journalFactory;

  private @TempDir Path directory;
  @AutoClose private final MeterRegistry meterRegistry = new SimpleMeterRegistry();
  private SegmentedJournal journal;

  private final List<AutoCloseable> closeables = new ArrayList<>();

  @AfterEach
  void tearDown() {
    closeables.forEach(CloseHelper::quietClose);
  }

  @Test
  void shouldFindFirstAsqnInTailSegments() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);

    // write entries with known ASQNs across multiple segments
    journal.append(10, journalFactory.entry()); // segment 1, entry 1
    journal.append(20, journalFactory.entry()); // segment 1, entry 2
    journal.append(30, journalFactory.entry()); // segment 2, entry 1
    journal.append(40, journalFactory.entry()); // segment 2, entry 2

    // when - get tail segments starting from segment 2
    final var tailSegments = journal.getTailSegments(3);

    // then - first ASQN should be 30 (first entry in segment 2)
    assertThat(tailSegments.firstAsqn()).isPresent().hasValue(30L);
  }

  @Test
  void shouldKeepFlushedIndexWhenResetFails() throws Exception {
    // given - a flushed record, and a first segment that cannot be renamed for deletion
    journalFactory = new TestJournalFactory(5);
    final var segments = journalFactory.segmentsManager(directory);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.flush();
    final var renameTarget = segments.getFirstSegment().file().getFileMarkedForDeletion();
    Files.createFile(renameTarget);

    // when
    assertThatThrownBy(() -> journal.reset(101))
        .hasRootCauseInstanceOf(FileAlreadyExistsException.class);
    Files.delete(renameTarget);
    journal.close();

    // then - closing flushed the old segment, without claiming index 100 as flushed
    try (final var reopened = journalFactory.journal(journalFactory.segmentsManager(directory))) {
      assertThat(reopened.getLastIndex()).isOne();
    }
  }

  @Test
  void shouldNotStopJournalWhenResetFailsToRenameSegment() throws Exception {
    // given - a reset that fails to rename the first segment, without syncing anything
    journalFactory = new TestJournalFactory(5);
    final var segments = journalFactory.segmentsManager(directory);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    final var renameTarget = segments.getFirstSegment().file().getFileMarkedForDeletion();
    Files.createFile(renameTarget);
    assertThatThrownBy(() -> journal.reset(101))
        .hasRootCauseInstanceOf(FileAlreadyExistsException.class);

    // when
    final var flushFailure = catchThrowable(journal::flush);

    // then - only a failed sync stops the journal
    assertThat(flushFailure).isNull();
    assertThat(segments.flushFailure().get()).isNull();
  }

  @Test
  void shouldNotPublishDeletedRecordsWhenResetFailsHalfWay() throws Exception {
    // given - three flushed records in three segments, and a second one that cannot be renamed
    journalFactory = new TestJournalFactory(1);
    final var segments = journalFactory.segmentsManager(directory);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.flush();
    final var lastSegmentFile = segments.getLastSegment().file().file();
    final var renameTarget = segments.getNextSegment(1).file().getFileMarkedForDeletion();
    Files.createFile(renameTarget);

    // when - reset deletes the last segment, then fails to rename the second one
    assertThatThrownBy(() -> journal.reset(101))
        .hasRootCauseInstanceOf(FileAlreadyExistsException.class);
    assertThat(lastSegmentFile).doesNotExist();
    Files.delete(renameTarget);
    journal.close();

    // then - closing did not claim the deleted record as flushed
    assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isLessThanOrEqualTo(2);
    try (final var reopened = journalFactory.journal(journalFactory.segmentsManager(directory))) {
      assertThat(reopened.getLastIndex()).isEqualTo(2);
    }
  }

  @Test
  void shouldNotFlushAfterConcurrentTruncationFailsToSync() throws Exception {
    // given - a truncation held in syncing the segment descriptor, which then fails
    journalFactory = new TestJournalFactory(5);
    final var loader = spy(journalFactory.segmentLoader());
    doAnswer(call -> spy((Segment) call.callRealMethod()))
        .when(loader)
        .createSegment(any(), any(), anyLong(), any());
    final var segments = journalFactory.segmentsManager(directory, loader);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.flush();
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    final var syncing = new CountDownLatch(1);
    final var failSync = new CountDownLatch(1);
    final var syncFailure = new SyncFailed("Failed to sync", new IOException("Input/output error"));
    doAnswer(
            call -> {
              syncing.countDown();
              Uninterruptibles.awaitUninterruptibly(failSync);
              throw syncFailure;
            })
        .when(segments.getLastSegment())
        .resetLastEntryInDescriptor();
    final var truncation =
        CompletableFuture.supplyAsync(() -> catchThrowable(() -> journal.deleteAfter(2)));
    syncing.await();

    // when - a flush, e.g. a delayed one, waits for the truncation
    final var flushFailure = new AtomicReference<Throwable>();
    final var flushing = new Thread(() -> flushFailure.set(catchThrowable(journal::flush)));
    flushing.start();
    Awaitility.await("flush waits for the truncation")
        .until(() -> flushing.getState() == Thread.State.WAITING || !flushing.isAlive());
    failSync.countDown();
    flushing.join();

    // then
    assertThat(truncation.join()).isSameAs(syncFailure);
    assertThat(flushFailure.get()).isInstanceOf(FlushException.class);
    assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isOne();
  }

  @Test
  void shouldFailFlushWhenNextSegmentFailsToSync() throws Exception {
    // given
    failToSyncNextSegment(ForkJoinPool.commonPool());

    // when - the second segment is far from full, so nothing requests the third one yet
    final var flushFailure = catchThrowable(journal::flush);

    // then
    assertThat(flushFailure).isInstanceOf(FlushException.class);
    assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isEqualTo(2);
  }

  @Test
  void shouldRejectWritesAfterNextSegmentFailedToSync() throws Exception {
    // given
    failToSyncNextSegment(ForkJoinPool.commonPool());

    // when - the second segment still has room, so the append does not need the third one
    final var appendFailure = catchThrowable(() -> journal.append(journalFactory.entry()));

    // then
    assertThat(appendFailure).isInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(3);
  }

  @Test
  void shouldRejectCompactionAfterNextSegmentFailedToSync() throws Exception {
    // given
    final var segments = failToSyncNextSegment(Runnable::run);
    final var firstSegment = segments.getFirstSegment().file().file();

    // when
    final var compactionFailure = catchThrowable(() -> journal.deleteUntil(3));

    // then - deleting the first segment would sync the directory that failed to sync again
    assertThat(compactionFailure).isInstanceOf(SyncFailed.class);
    assertThat(firstSegment).exists();
  }

  @Test
  void shouldRejectTruncationQueuedBehindFailingFlush() throws Exception {
    // given - a flush, e.g. a delayed one, which fails while a truncation waits for it
    final var failingFlush = holdFlushThatFails();
    final var truncation = new CompletableFuture<Void>();
    final var truncating =
        new Thread(
            () -> {
              try {
                journal.deleteAfter(1);
                truncation.complete(null);
              } catch (final RuntimeException e) {
                truncation.completeExceptionally(e);
              }
            });
    truncating.start();
    Awaitility.await("truncation waits for the flush")
        .until(() -> truncating.getState() == Thread.State.WAITING || !truncating.isAlive());

    // when
    failingFlush.run();

    // then
    assertThat(truncation)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(3);
  }

  @Test
  void shouldRejectResetQueuedBehindFailingFlush() throws Exception {
    // given - a flush, e.g. a delayed one, which fails while a reset waits for it
    final var failingFlush = holdFlushThatFails();
    final var reset = new CompletableFuture<Void>();
    final var resetting =
        new Thread(
            () -> {
              try {
                journal.reset(10);
                reset.complete(null);
              } catch (final RuntimeException e) {
                reset.completeExceptionally(e);
              }
            });
    resetting.start();
    Awaitility.await("reset waits for the flush")
        .until(() -> resetting.getState() == Thread.State.WAITING || !resetting.isAlive());

    // when
    failingFlush.run();

    // then
    assertThat(reset)
        .failsWithin(Duration.ofSeconds(10))
        .withThrowableThat()
        .withCauseInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(3);
  }

  @Test
  void shouldRejectWritesAfterDeletedSegmentsFailedToSync() {
    // given
    failToSyncDeletedSegments();

    // when
    final var appendFailure = catchThrowable(() -> journal.append(journalFactory.entry()));

    // then
    assertThat(appendFailure).isInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(4);
  }

  @Test
  void shouldRejectReplicatedRecordAfterDeletedSegmentsFailedToSync() {
    // given
    failToSyncDeletedSegments();
    final var nextRecord = recordFromAnotherJournal(5);

    // when
    final var appendFailure = catchThrowable(() -> journal.append(nextRecord));

    // then
    assertThat(appendFailure).isInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(4);
  }

  @Test
  void shouldRejectSerializedRecordAfterDeletedSegmentsFailedToSync() {
    // given
    failToSyncDeletedSegments();
    final var nextRecord = recordFromAnotherJournal(5);
    final var serializedRecord = BufferUtil.bufferAsArray(nextRecord.serializedRecord());

    // when
    final var appendFailure =
        catchThrowable(() -> journal.append(nextRecord.checksum(), serializedRecord));

    // then
    assertThat(appendFailure).isInstanceOf(SyncFailed.class);
    assertThat(journal.getLastIndex()).isEqualTo(4);
  }

  @Test
  void shouldFailWhenDeletingSegmentsToFreeDiskSpaceFailsToSync() throws Exception {
    // given - every segment is created when needed, the first time out of disk space
    journalFactory = new TestJournalFactory(1);
    final var outOfDiskSpace = new AtomicBoolean();
    final var loader = spy(journalFactory.segmentLoader());
    doThrow(new OutOfDiskSpace("No space left on device"))
        .when(loader)
        .createUninitializedSegment(any(), any(), any());
    doAnswer(
            call -> {
              if (outOfDiskSpace.getAndSet(false)) {
                throw new OutOfDiskSpace("No space left on device");
              }
              return call.callRealMethod();
            })
        .when(loader)
        .createSegment(any(), any(), anyLong(), any());
    final var segments = journalFactory.segmentsManager(directory, loader, Runnable::run);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    // a compaction fails to rename the first segment, which stays queued for deletion
    final var deletedFirstSegment =
        Files.createFile(segments.getFirstSegment().file().getFileMarkedForDeletion());
    journal.deleteUntil(2);
    Files.delete(deletedFirstSegment);
    outOfDiskSpace.set(true);

    // when - running out of disk space deletes the queued segment at once, which fails to sync
    final Throwable appendFailure;
    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      fileUtil
          .when(() -> FileUtil.flushDirectory(any()))
          .thenThrow(new IOException("Input/output error"));
      appendFailure = catchThrowable(() -> journal.append(journalFactory.entry()));
    }

    // then
    assertThat(appendFailure).isInstanceOf(SyncFailed.class);
    assertThatThrownBy(() -> journal.append(journalFactory.entry())).isInstanceOf(SyncFailed.class);
  }

  /**
   * Leaves {@link #journal} with entries 1 to 3, in segments of two entries, after preparing the
   * third segment failed to sync. Entries 1 and 2 were flushed.
   */
  private SegmentsManager failToSyncNextSegment(final Executor deletionExecutor) {
    journalFactory = new TestJournalFactory(2);
    final var loader = spy(journalFactory.segmentLoader());
    doAnswer(
            call -> {
              final Path segmentFile = call.getArgument(0);
              try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
                fileUtil
                    .when(() -> FileUtil.flushDirectory(segmentFile.getParent()))
                    .thenThrow(new IOException("Input/output error"));
                return call.callRealMethod();
              }
            })
        .when(loader)
        .createUninitializedSegment(any(), any(), any());
    final var segments = journalFactory.segmentsManager(directory, loader, deletionExecutor);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    CheckedRunnable.toUnchecked(journal::flush).run();
    // the first record in the second segment starts preparing the third one
    journal.append(journalFactory.entry());
    Awaitility.await("next segment failed to sync")
        .until(() -> segments.flushFailure().get() != null);
    return segments;
  }

  /**
   * Leaves {@link #journal} with entries 1 to 3, and a flush of them in another thread that holds
   * on just before storing the last flushed index. Running the returned runnable lets it fail
   * there, as if syncing the meta store failed.
   */
  private Runnable holdFlushThatFails() throws InterruptedException {
    journalFactory = new TestJournalFactory(5);
    journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    final var storing = new CountDownLatch(1);
    final var fail = new CountDownLatch(1);
    journalFactory
        .metaStore()
        .setOnStoreFlushedIndex(
            () -> {
              journalFactory.metaStore().setOnStoreFlushedIndex(null);
              storing.countDown();
              Uninterruptibles.awaitUninterruptibly(fail);
              throw new UncheckedIOException(new IOException("Input/output error"));
            });
    final var flush = CompletableFuture.runAsync(CheckedRunnable.toUnchecked(journal::flush));
    storing.await();
    return () -> {
      fail.countDown();
      assertThat(flush).failsWithin(Duration.ofSeconds(10));
    };
  }

  /** Leaves {@link #journal} with entries 1 to 4, after compacting it failed to sync. */
  private void failToSyncDeletedSegments() {
    // one entry per segment, deleted in the calling thread
    journalFactory = new TestJournalFactory(1);
    final var segments = journalFactory.segmentsManager(directory, Runnable::run);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    try (final var fileUtil = mockStatic(FileUtil.class, CALLS_REAL_METHODS)) {
      fileUtil
          .when(() -> FileUtil.flushDirectory(any()))
          .thenThrow(new IOException("Input/output error"));
      journal.deleteUntil(2);
    }
  }

  @Test
  void shouldRejectWritesAfterTruncationFailsToSyncTheDescriptor() throws Exception {
    // given - a segment whose descriptor fails to sync once armed
    final var failing = new AtomicBoolean();
    journal = openJournalFailingToSyncSegment(5, failing, offset -> offset == 0);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.flush();

    // when
    failing.set(true);
    final var truncationFailure = catchThrowable(() -> journal.deleteAfter(1));

    // then - the descriptor may still point at the truncated records after a restart
    assertThat(truncationFailure).isInstanceOf(SyncFailed.class);
    failing.set(false);
    assertThatThrownBy(() -> journal.append(journalFactory.entry())).isInstanceOf(SyncFailed.class);
    assertThatThrownBy(() -> journal.flush()).isInstanceOf(FlushException.class);
  }

  @Test
  void shouldRejectWritesAfterTruncationFailsToSyncTheEndOfRecords() throws Exception {
    // given - a reader past the truncation index, which keeps the deleted records readable, and a
    // segment whose invalidated frame fails to sync once armed
    final var failing = new AtomicBoolean();
    journal = openJournalFailingToSyncSegment(5, failing, offset -> offset > 0);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.flush();
    final var reader = journal.openConcurrentReader();
    reader.seekToLast();
    reader.next();

    // when
    failing.set(true);
    final var truncationFailure = catchThrowable(() -> journal.deleteAfter(1));

    // then - a restart could read the records after the truncation again
    assertThat(truncationFailure).isInstanceOf(SyncFailed.class);
    failing.set(false);
    assertThatThrownBy(() -> journal.append(journalFactory.entry())).isInstanceOf(SyncFailed.class);
  }

  @Test
  void shouldRejectWritesAfterResetFailsToSyncTheNewSegmentDescriptor() throws Exception {
    // given - the segment that a reset starts at fails to sync its descriptor once armed
    journalFactory = new TestJournalFactory(2);
    final var failing = new AtomicBoolean();
    final var loader = spy(journalFactory.segmentLoader());
    doAnswer(
            call -> {
              final var created = (UninitializedSegment) call.callRealMethod();
              final var failingBuffer = spy(created.buffer());
              doAnswer(
                      force -> {
                        if (failing.get()) {
                          throw new UncheckedIOException(new IOException("Input/output error"));
                        }
                        return force.callRealMethod();
                      })
                  .when(failingBuffer)
                  .force(anyInt(), anyInt());
              return new UninitializedSegment(
                  created.file(),
                  created.segmentId(),
                  created.maxSegmentSize(),
                  failingBuffer,
                  created.journalIndex());
            })
        .when(loader)
        .createUninitializedSegment(any(), any(), any());
    journal =
        journalFactory.journal(
            journalFactory.directSegmentsManager(directory, loader, journalFactory.metaStore()));
    closeables.add(journal);
    // the first record of the second segment prepares the third, the one the reset starts at
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.flush();

    // when
    failing.set(true);
    final var resetFailure = catchThrowable(() -> journal.reset(10));

    // then - the old segments may be the only ones to survive a restart
    assertThat(resetFailure).isInstanceOf(SyncFailed.class);
    failing.set(false);
    assertThatThrownBy(() -> journal.append(journalFactory.entry())).isInstanceOf(SyncFailed.class);
  }

  /**
   * A journal whose first segment fails to force a part of its mapped buffer to disk while {@code
   * failing} is set, as when the kernel reports an I/O error in {@code msync}. Only forcing a range
   * starting at an offset that {@code failsAtOffset} accepts fails.
   */
  private SegmentedJournal openJournalFailingToSyncSegment(
      final int entriesPerSegment, final AtomicBoolean failing, final IntPredicate failsAtOffset) {
    journalFactory = new TestJournalFactory(entriesPerSegment);
    final var loader = spy(journalFactory.segmentLoader());
    final var replaced = new AtomicBoolean();
    doAnswer(
            call -> {
              final var created = (Segment) call.callRealMethod();
              if (replaced.getAndSet(true)) {
                return created;
              }
              final var descriptor = created.descriptor();
              final var file = created.file();
              created.close();
              final MappedByteBuffer buffer;
              try (final var channel =
                  FileChannel.open(
                      file.file(), StandardOpenOption.READ, StandardOpenOption.WRITE)) {
                buffer = channel.map(MapMode.READ_WRITE, 0, descriptor.maxSegmentSize());
              }
              buffer.order(ByteOrder.LITTLE_ENDIAN);
              final var failingBuffer = spy(buffer);
              doAnswer(
                      force -> {
                        if (failing.get() && failsAtOffset.test(force.getArgument(0))) {
                          throw new UncheckedIOException(new IOException("Input/output error"));
                        }
                        return force.callRealMethod();
                      })
                  .when(failingBuffer)
                  .force(anyInt(), anyInt());
              return new Segment(
                  file,
                  descriptor,
                  SegmentDescriptorSerializer.currentSerializer(),
                  failingBuffer,
                  call.getArgument(2),
                  call.getArgument(3),
                  journalFactory.metrics());
            })
        .when(loader)
        .createSegment(any(), any(), anyLong(), any());
    final var journal = journalFactory.journal(journalFactory.segmentsManager(directory, loader));
    closeables.add(journal);
    return journal;
  }

  /** A record a follower would replicate, valid as the next one of {@link #journal}. */
  private JournalRecord recordFromAnotherJournal(final long index) {
    final var sourceFactory = new TestJournalFactory();
    try (final var source =
        sourceFactory.journal(sourceFactory.segmentsManager(directory.resolve("source")))) {
      JournalRecord record = null;
      for (long i = 1; i <= index; i++) {
        record = source.append(sourceFactory.entry());
      }
      final var persisted = (PersistedJournalRecord) record;
      return new PersistedJournalRecord(
          persisted.metadata(),
          new RecordData(
              persisted.index(), persisted.asqn(), BufferUtil.cloneBuffer(persisted.data())),
          BufferUtil.cloneBuffer(persisted.serializedRecord()),
          persisted.size());
    }
  }

  @Test
  void shouldNotStoreFlushedIndexPastConcurrentTruncation() throws Exception {
    // given - a flush, e.g. a delayed one, held just before it stores the last flushed index 3
    journalFactory = new TestJournalFactory(5);
    final var segments = journalFactory.segmentsManager(directory);
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    final var storing = new CountDownLatch(1);
    final var store = new CountDownLatch(1);
    journalFactory
        .metaStore()
        .setOnStoreFlushedIndex(
            () -> {
              journalFactory.metaStore().setOnStoreFlushedIndex(null);
              storing.countDown();
              Uninterruptibles.awaitUninterruptibly(store);
            });
    final var flush = CompletableFuture.runAsync(CheckedRunnable.toUnchecked(journal::flush));
    storing.await();

    // when - the journal is truncated to index 1 meanwhile
    final var truncating = new Thread(() -> journal.deleteAfter(1));
    truncating.start();
    Awaitility.await("truncation waits for the flush")
        .until(() -> truncating.getState() == Thread.State.WAITING || !truncating.isAlive());
    store.countDown();
    flush.get();
    truncating.join();

    // then - after a crash, without another flush, the journal still starts
    segments.getFirstSegment().flush();
    segments.close();
    try (final var reopened = journalFactory.journal(journalFactory.segmentsManager(directory))) {
      assertThat(reopened.getLastIndex()).isOne();
    }
  }

  @Test
  void shouldFindFirstAsqnSkippingAsqnIgnoreEntries() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);

    // write entries, some with ASQN_IGNORE
    journal.append(10, journalFactory.entry()); // segment 1, entry 1
    journal.append(20, journalFactory.entry()); // segment 1, entry 2
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 1 - ignored
    journal.append(50, journalFactory.entry()); // segment 2, entry 2

    // when - get tail segments starting from segment 2
    final var tailSegments = journal.getTailSegments(3);

    // then - first ASQN should be 50 (first non-ignored entry)
    assertThat(tailSegments.firstAsqn()).isPresent().hasValue(50L);
  }

  @Test
  void shouldReturnEmptyAsqnWhenAllEntriesHaveAsqnIgnore() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);

    // write entries with ASQNs in first segment
    journal.append(10, journalFactory.entry()); // segment 1, entry 1
    journal.append(20, journalFactory.entry()); // segment 1, entry 2
    // write only ASQN_IGNORE entries in second segment
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 1
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 2

    // when - get tail segments starting from segment 2
    final var tailSegments = journal.getTailSegments(3);

    // then - first ASQN should be empty since all entries have ASQN_IGNORE
    assertThat(tailSegments.firstAsqn()).isEmpty();
  }

  @Test
  void shouldFindFirstAsqnInLaterSegmentWhenEarlierSegmentsHaveOnlyAsqnIgnore() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);

    // first segment has valid ASQNs
    journal.append(10, journalFactory.entry()); // segment 1, entry 1
    journal.append(20, journalFactory.entry()); // segment 1, entry 2
    // second segment has only ASQN_IGNORE
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 1
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 2
    // third segment has valid ASQNs
    journal.append(100, journalFactory.entry()); // segment 3, entry 1
    journal.append(200, journalFactory.entry()); // segment 3, entry 2

    // when - get tail segments starting from segment 2
    final var tailSegments = journal.getTailSegments(3);

    // then - first ASQN should be 100 (first valid ASQN in segment 3, skipping segment 2)
    assertThat(tailSegments.firstAsqn()).isPresent().hasValue(100L);
  }

  @Test
  void shouldReturnEmptyAsqnWhenMultipleSegmentsHaveOnlyAsqnIgnore() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);

    // first segment has valid ASQNs (not in tail)
    journal.append(10, journalFactory.entry()); // segment 1, entry 1
    journal.append(20, journalFactory.entry()); // segment 1, entry 2
    // second and third segments have only ASQN_IGNORE
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 1
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 2, entry 2
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 3, entry 1
    journal.append(ASQN_IGNORE, journalFactory.entry()); // segment 3, entry 2

    // when - get tail segments starting from segment 2
    final var tailSegments = journal.getTailSegments(3);

    // then - first ASQN should be empty since all tail entries have ASQN_IGNORE
    assertThat(tailSegments.firstAsqn()).isEmpty();
  }

  @Test
  void shouldDeleteIndexMappingsOnReset() {
    // given
    journal = openJournal(10);
    // append until there are two index mappings
    journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());
    assertThat(journal.getJournalIndex().lookup(1)).isNotNull();
    assertThat(journal.getJournalIndex().lookup(2)).isNotNull();

    // when
    journal.reset(journal.getLastIndex());

    // then
    assertThat(journal.getJournalIndex().lookup(1)).isNull();
    assertThat(journal.getJournalIndex().lookup(2)).isNull();
  }

  @Test
  void shouldUpdateIndexMappingsOnCompact() {
    // given
    final int entriesPerSegment = 10;
    journal = openJournal(entriesPerSegment);
    for (int i = 0; i < 3 * entriesPerSegment; i++) {
      journal.append(i + 1, journalFactory.entry());
    }
    assertThat(journal.getJournalIndex().lookup(entriesPerSegment)).isNotNull();

    // when - delete first segment
    journal.deleteUntil(entriesPerSegment + 1);

    // then
    final IndexInfo lookup = journal.getJournalIndex().lookup(entriesPerSegment - 1);
    assertThat(lookup).isNull();
    assertThat(journal.getJournalIndex().lookup(3 * entriesPerSegment)).isNotNull();
  }

  @Test
  void shouldUpdateIndexMappingsOnTruncate() {
    // given
    final int entriesPerSegment = 10;
    journal = openJournal(entriesPerSegment);
    journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());

    assertThat(journal.getJournalIndex().lookup(1)).isNotNull();
    assertThat(journal.getJournalIndex().lookup(2).index()).isEqualTo(2);

    // when
    journal.deleteAfter(1);

    // then
    assertThat(journal.getJournalIndex().lookup(1)).isNotNull();
    assertThat(journal.getJournalIndex().lookup(2).index()).isOne();
  }

  @Test
  void shouldCreateNewSegmentIfEntryExceedsBuffer() {
    // given
    final int asqn = 1;
    // one entry fits but not two
    journal = openJournal(1);

    final JournalReader reader = journal.openReader();

    // when
    for (int i = 0; i < 2; i++) {
      journal.append(asqn + i, journalFactory.entry());
    }

    // then
    assertThat(journal.getFirstSegment()).isNotEqualTo(journal.getLastSegment());

    for (int i = 0; i < 2; i++) {
      assertThat(reader.hasNext()).isTrue();
      final JournalRecord entry = reader.next();
      assertThat(entry.asqn()).isEqualTo(asqn + i);
      assertThat(entry.data()).isEqualTo(journalFactory.entryData());
    }
  }

  @Test
  void shouldNotTruncateIfIndexIsHigherThanLast() {
    // given
    final int asqn = 1;
    journal = openJournal(1);
    final JournalReader reader = journal.openReader();

    // when
    long lastIndex = -1;
    for (int i = 0; i < 2; i++) {
      lastIndex = journal.append(asqn + i, journalFactory.entry()).index();
    }
    journal.deleteAfter(lastIndex);

    // then
    for (int i = 0; i < 2; i++) {
      assertThat(reader.hasNext()).isTrue();
      final JournalRecord entry = reader.next();
      assertThat(entry.asqn()).isEqualTo(asqn + i);
      assertThat(entry.data()).isEqualTo(journalFactory.entryData());
    }
  }

  @Test
  void shouldNotCompactIfIndexIsLowerThanFirst() {
    // given
    final int asqn = 1;
    journal = openJournal(1);
    final JournalReader reader = journal.openReader();

    // when
    final var firstRecord = journal.append(asqn, journalFactory.entry());
    final var secondRecord = journal.append(asqn + 1, journalFactory.entry());
    journal.deleteUntil(firstRecord.index());

    // then
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(firstRecord);
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(secondRecord);
  }

  @Test
  void shouldTruncateNextEntry() {
    // given
    journal = openJournal(2);
    final JournalReader reader = journal.openReader();

    // when
    final var firstRecord = journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry()).index();
    journal.append(3, journalFactory.entry()).index();

    assertThat(reader.next()).isEqualTo(firstRecord);
    journal.deleteAfter(firstRecord.index());

    // then
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldTruncateReadEntry() {
    // given
    journal = openJournal(2);
    final JournalReader reader = journal.openReader();

    // when
    final long first = journal.append(1, journalFactory.entry()).index();
    journal.append(2, journalFactory.entry()).index();

    assertThat(reader.hasNext()).isTrue();
    journal.deleteAfter(first - 1);

    // then
    assertThat(reader.hasNext()).isFalse();
    assertThat(journal.getLastIndex()).isZero();
  }

  @Test
  void shouldTruncateNextSegment() {
    // given
    journal = openJournal(1);
    final JournalReader reader = journal.openReader();

    // when
    final var firstRecord = journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());
    journal.deleteAfter(firstRecord.index());

    // then
    assertThat(reader.next()).isEqualTo(firstRecord);
    assertThat(reader.hasNext()).isFalse();
    assertThat(journal.getLastIndex()).isEqualTo(firstRecord.index());
  }

  @Test
  void shouldReadSegmentStartAfterMidSegmentTruncate() {
    final int entryPerSegment = 2;
    journal = openJournal(2);
    final JournalReader reader = journal.openReader();

    // when
    long lastIndex = -1;
    for (int i = 0; i < entryPerSegment * 2; i++) {
      lastIndex = journal.append(i + 1, journalFactory.entry()).index();
    }
    journal.deleteAfter(lastIndex - 1);

    // then
    assertThat(reader.seek(lastIndex - 1)).isEqualTo(lastIndex - 1);
    assertThat(reader.next().index()).isEqualTo(lastIndex - 1);
    assertThat(journal.getLastIndex()).isEqualTo(lastIndex - 1);
  }

  @Test
  void shouldReadTruncatedSegmentCorrectlyAfterRestart() {
    final int entryPerSegment = 5;
    journal = openJournal(entryPerSegment);
    for (int i = 0; i < entryPerSegment * 2; i++) {
      journal.append(i + 1, journalFactory.entry()).index();
    }

    final long truncateIndex = 3;
    journal.deleteAfter(truncateIndex);

    // when
    journal.close();
    journal = openJournal(entryPerSegment);
    final var reader = journal.openReader();
    journal.append(10, journalFactory.entry());

    // then
    assertThat(reader.seek(truncateIndex)).isEqualTo(truncateIndex);
    assertThat(reader.next().index()).isEqualTo(truncateIndex);
    assertThat(journal.getLastIndex()).isEqualTo(truncateIndex + 1);
  }

  @Test
  void shouldNotOverwriteDeletedRecordsThatAReaderRead() {
    // given - a reader that read a record which is deleted afterwards
    journal = openJournal("aaaa", 4);
    final var reader = journal.openConcurrentReader();
    journal.append(1, journalFactory.entry());
    final var deletedIndex = journal.append(2, journalFactory.entry()).index();
    reader.next();
    final var deletedRecord = reader.next();

    // when - a new record is written at the index of the deleted one
    journal.deleteAfter(deletedIndex - 1);
    final var newRecord = journal.append(2, entry("bbbb"));

    // then - the record the reader is still holding is unchanged
    assertThat(newRecord.index()).isEqualTo(deletedIndex);
    assertThat(BufferUtil.bufferAsString(deletedRecord.data())).isEqualTo("aaaa");
  }

  @Test
  void shouldKeepDeletedSegmentReadableForAReaderThatReadFromIt() {
    // given - a reader that read a record from a segment which is deleted afterwards
    journal = openJournal("aaaa", 1);
    final var reader = journal.openReader();
    final var keptIndex = journal.append(1, journalFactory.entry()).index();
    journal.append(2, entry("bbbb"));
    reader.next();
    final var deletedRecord = reader.next();

    // when - the whole segment holding that record is deleted
    journal.deleteAfter(keptIndex);

    // then - the record the reader is still holding is readable, i.e. the segment is still mapped
    assertThat(BufferUtil.bufferAsString(deletedRecord.data())).isEqualTo("bbbb");
  }

  @Test
  void shouldReadRecordsWrittenAfterTheReaderReadDeletedRecords() {
    // given - a reader that read a record which is deleted afterwards
    journal = openJournal("aaaa", 4);
    final var reader = journal.openReader();
    journal.append(1, journalFactory.entry());
    final var deletedIndex = journal.append(2, journalFactory.entry()).index();
    reader.next();
    reader.next();

    // when
    journal.deleteAfter(deletedIndex - 1);
    journal.append(2, entry("bbbb"));

    // then - the reader reads the new record instead of the deleted one
    assertThat(reader.hasNext()).isTrue();
    final var record = reader.next();
    assertThat(record.index()).isEqualTo(deletedIndex);
    assertThat(BufferUtil.bufferAsString(record.data())).isEqualTo("bbbb");
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldReadRecordsWrittenAfterTheSegmentAReaderReadFromIsDeleted() {
    // given - a reader that read a record from a segment which is deleted afterwards
    journal = openJournal(1);
    final var reader = journal.openReader();
    final var keptIndex = journal.append(1, journalFactory.entry()).index();
    journal.append(2, journalFactory.entry());
    reader.next();
    reader.next();

    // when
    journal.deleteAfter(keptIndex);
    final var newRecord = journal.append(2, journalFactory.entry());

    // then
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next().index()).isEqualTo(newRecord.index());
  }

  @Test
  void shouldOverwriteDeletedRecordsThatOnlyANonConcurrentReaderRead() {
    // given - a reader on the writer's thread that read a record which is deleted afterwards
    journal = openJournal("aaaa", 4);
    final var reader = journal.openReader();
    final var keptIndex = journal.append(1, journalFactory.entry()).index();
    journal.append(2, journalFactory.entry());
    reader.next();
    reader.next();
    final var segment = journal.getLastSegment();

    // when
    journal.deleteAfter(keptIndex);
    journal.append(2, entry("bbbb"));

    // then - the deleted record is overwritten in place instead of in a new segment
    assertThat(journal.getLastSegment()).isSameAs(segment);
  }

  @Test
  void shouldNotReadDeletedRecordsAfterRestart() {
    // given - records deleted while a reader was holding them
    journal = openJournal("aaaa", 8);
    final var reader = journal.openConcurrentReader();
    journal.append(1, journalFactory.entry());
    final var deletedIndex = journal.append(2, journalFactory.entry()).index();
    journal.append(3, journalFactory.entry());
    reader.next();
    reader.next();
    reader.next();
    journal.deleteAfter(deletedIndex - 1);
    journal.append(2, entry("bbbb"));

    // when
    journal.close();
    journal = openJournal("aaaa", 8);

    // then - the deleted records are gone, and what replaced them is not
    assertThat(journal.getLastIndex()).isEqualTo(deletedIndex);
    final var records = new ArrayList<String>();
    final var reopenedReader = journal.openReader();
    while (reopenedReader.hasNext()) {
      records.add(BufferUtil.bufferAsString(reopenedReader.next().data()));
    }
    assertThat(records).containsExactly("aaaa", "bbbb");
  }

  @Test
  void shouldCompactUpToStartOfSegment() {
    final int entryPerSegment = 2;
    journal = openJournal(entryPerSegment);
    final JournalReader reader = journal.openReader();

    // when
    long lastIndex = -1;
    for (int i = 0; i < entryPerSegment * 2; i++) {
      lastIndex = journal.append(i + 1, journalFactory.entry()).index();
    }
    assertThat(reader.hasNext()).isTrue();
    journal.deleteUntil(lastIndex);

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(lastIndex - 1);
    reader.seekToFirst();
    assertThat(reader.next().index()).isEqualTo(lastIndex - 1);
  }

  // Regression test for https://github.com/camunda/camunda/issues/69324
  @Test
  void shouldDeleteCompactedSegmentFilesOutsideOfCompaction() {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journal = openJournal(2, deletions::add);
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    final JournalReader reader = journal.openReader();
    final Path logDirectory = directory.resolve("data");

    // when
    final boolean compacted = journal.deleteUntil(5);

    // then
    assertThat(compacted).isTrue();
    assertThat(journal.getFirstIndex()).isEqualTo(5);
    assertThat(reader.hasNext()).isFalse();
    assertThat(reader.seekToFirst()).isEqualTo(5);
    assertThat(journal.append(journalFactory.entry()).index()).isEqualTo(7);
    assertThat(deletions).hasSize(1);
    assertThat(pendingSegmentDeletions()).isEqualTo(2);
    assertThat(logDirectory)
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-2.log"));

    // when
    deletions.poll().run();

    // then
    assertThat(logDirectory)
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"))
        .isDirectoryNotContaining(
            p -> SegmentFile.isDeletedSegmentFile(JOURNAL_NAME, p.getFileName().toString()))
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-3.log"));
    assertThat(pendingSegmentDeletions()).isZero();
    assertThat(
            journalFactory
                .meterRegistry()
                .get(JournalMetricsDoc.SEGMENT_DELETION_TIME.getName())
                .timer()
                .count())
        .isEqualTo(2);
  }

  @Test
  void shouldResetAfterPendingSegmentDeletionIsDone() {
    // given
    journal = openJournal(2, CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS));
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(5);

    // when
    journal.reset(100);
    journal.append(journalFactory.entry());
    journal.close();

    // then
    journal = openJournal(2);
    assertThat(journal.getFirstIndex()).isEqualTo(100);
    assertThat(journal.getLastIndex()).isEqualTo(100);
  }

  @Test
  void shouldDeleteCompactedSegmentFilesOnClose() {
    // given
    journal = openJournal(2, CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS));
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(5);

    // when
    journal.close();

    // then
    assertThat(directory.resolve("data"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"))
        .isDirectoryNotContaining(
            p -> SegmentFile.isDeletedSegmentFile(JOURNAL_NAME, p.getFileName().toString()));
  }

  @Test
  void shouldRetryFailedSegmentDeletionInOrder() throws IOException {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journal = openJournal(2, deletions::add);
    for (int i = 0; i < 8; i++) {
      journal.append(journalFactory.entry());
    }
    final Path logDirectory = directory.resolve("data");
    final Path firstSegment = logDirectory.resolve("journal-1.log");
    final Path movedFirstSegment = directory.resolve("journal-1.log.moved");
    Files.move(firstSegment, movedFirstSegment);
    journal.deleteUntil(5);

    // when
    deletions.poll().run();

    // then
    assertThat(logDirectory)
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-2.log"));
    assertThat(pendingSegmentDeletions()).isEqualTo(2);

    // when
    Files.move(movedFirstSegment, firstSegment);
    journal.deleteUntil(5);
    deletions.poll().run();

    // then
    assertThat(logDirectory)
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"));

    // when
    journal.deleteUntil(7);
    deletions.poll().run();

    // then
    assertThat(logDirectory)
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-3.log"))
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-4.log"));
    journal.close();
    journal = openJournal(2);
    assertThat(journal.getFirstIndex()).isEqualTo(7);
    assertThat(journal.getLastIndex()).isEqualTo(8);
  }

  @Test
  void shouldRetryFailedSegmentDeletionBelowFirstIndex() throws IOException {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journal = openJournal(2, deletions::add);
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    final Path logDirectory = directory.resolve("data");
    final Path firstSegment = logDirectory.resolve("journal-1.log");
    final Path movedFirstSegment = directory.resolve("journal-1.log.moved");
    Files.move(firstSegment, movedFirstSegment);
    journal.deleteUntil(5);
    deletions.poll().run();
    Files.move(movedFirstSegment, firstSegment);

    // when
    final boolean compacted = journal.deleteUntil(0);
    deletions.poll().run();

    // then
    assertThat(compacted).isFalse();
    assertThat(logDirectory)
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"));
  }

  @Test
  void shouldKeepSegmentFilesWhenDeletionFailsOnClose() throws IOException {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journal = openJournal(2, deletions::add);
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    final Path logDirectory = directory.resolve("data");
    final Path firstSegment = logDirectory.resolve("journal-1.log");
    final Path movedFirstSegment = directory.resolve("journal-1.log.moved");
    Files.move(firstSegment, movedFirstSegment);
    journal.deleteUntil(5);
    deletions.poll().run();

    // when
    journal.close();

    // then
    assertThat(logDirectory)
        .isDirectoryContaining(p -> p.getFileName().toString().equals("journal-2.log"));
    assertThat(pendingSegmentDeletions()).isZero();
    Files.move(movedFirstSegment, firstSegment);
    journal = openJournal(2);
    assertThat(journal.getFirstIndex()).isEqualTo(1);
    assertThat(journal.getLastIndex()).isEqualTo(6);
  }

  @Test
  void shouldDeleteSegmentsAfterRejectedDeletion() {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    final AtomicBoolean rejectNext = new AtomicBoolean(true);
    journal =
        openJournal(
            2,
            task -> {
              if (rejectNext.getAndSet(false)) {
                throw new RejectedExecutionException("rejected");
              }
              deletions.add(task);
            });
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(5);

    // when
    journal.deleteUntil(5);
    deletions.poll().run();

    // then
    assertThat(directory.resolve("data"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"));
  }

  @Test
  void shouldDeleteSegmentsOfFailedDeletionOnReset() throws IOException {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journal = openJournal(2, deletions::add);
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    final Path logDirectory = directory.resolve("data");
    final Path firstSegment = logDirectory.resolve("journal-1.log");
    final Path movedFirstSegment = directory.resolve("journal-1.log.moved");
    Files.move(firstSegment, movedFirstSegment);
    journal.deleteUntil(5);
    deletions.poll().run();
    Files.move(movedFirstSegment, firstSegment);

    // when
    journal.reset(100);
    journal.append(journalFactory.entry());

    // then
    assertThat(logDirectory)
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"));
    journal.close();
    journal = openJournal(2);
    assertThat(journal.getFirstIndex()).isEqualTo(100);
    assertThat(journal.getLastIndex()).isEqualTo(100);
  }

  @Test
  void shouldRetrySegmentCreationWhenDeletionFreesSpaceConcurrently() {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    final AtomicBoolean diskFull = new AtomicBoolean();
    final AtomicInteger allocations = new AtomicInteger();
    final SegmentAllocator allocator =
        (channel, fd, segmentSize) -> {
          if (diskFull.get()) {
            final int allocation = allocations.incrementAndGet();
            if (allocation <= 2) {
              if (allocation == 2) {
                // the deletion completes after the disk check, but before the caller reacts
                deletions.poll().run();
              }
              throw new OutOfDiskSpace("Disk is full");
            }
          }
          SegmentAllocator.posix(SegmentAllocator.noop()).allocate(channel, fd, segmentSize);
        };
    journalFactory = new TestJournalFactory("test", 2, allocator);
    journal = journalFactory.journal(journalFactory.segmentsManager(directory, deletions::add));
    closeables.add(journal);
    for (int i = 0; i < 4; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(3);
    diskFull.set(true);

    // when
    for (int i = 0; i < 2; i++) {
      journal.append(journalFactory.entry());
    }
    final var record = journal.append(journalFactory.entry());

    // then
    assertThat(record.index()).isEqualTo(7);
  }

  @Test
  void shouldWaitForRunningSegmentDeletionOnClose() throws Exception {
    // given
    final CountDownLatch deletionStarted = new CountDownLatch(1);
    final CountDownLatch releaseDeletion = new CountDownLatch(1);
    final Executor blockingExecutor =
        task ->
            new Thread(
                    () -> {
                      deletionStarted.countDown();
                      try {
                        releaseDeletion.await();
                      } catch (final InterruptedException e) {
                        Thread.currentThread().interrupt();
                      }
                      task.run();
                    })
                .start();
    closeables.add(releaseDeletion::countDown);
    journal = openJournal(2, blockingExecutor);
    for (int i = 0; i < 6; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(5);
    assertThat(deletionStarted.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    final var closed = CompletableFuture.runAsync(journal::close);

    // then
    assertThatThrownBy(() -> closed.get(200, TimeUnit.MILLISECONDS))
        .isInstanceOf(TimeoutException.class);
    releaseDeletion.countDown();
    closed.get(10, TimeUnit.SECONDS);
    assertThat(directory.resolve("data"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-1.log"))
        .isDirectoryNotContaining(p -> p.getFileName().toString().equals("journal-2.log"));
  }

  @Test
  void shouldKeepOutOfDiskSpaceWhenSegmentDeletionFails() throws IOException {
    // given
    final Queue<Runnable> deletions = new ConcurrentLinkedQueue<>();
    closeables.add(() -> deletions.forEach(Runnable::run));
    journalFactory = new TestJournalFactory("test", 2, createFailingSegmentAllocator(4));
    journal = journalFactory.journal(journalFactory.segmentsManager(directory, deletions::add));
    closeables.add(journal);
    for (int i = 0; i < 4; i++) {
      journal.append(journalFactory.entry());
    }
    Files.move(
        directory.resolve("data").resolve("journal-1.log"),
        directory.resolve("journal-1.log.moved"));
    journal.deleteUntil(3);
    deletions.poll().run();
    for (int i = 0; i < 2; i++) {
      journal.append(journalFactory.entry());
    }

    // when - then
    assertThatThrownBy(() -> journal.append(journalFactory.entry()))
        .isInstanceOf(OutOfDiskSpace.class)
        .satisfies(error -> assertThat(error.getSuppressed()).isNotEmpty());
  }

  @Test
  void shouldWaitForPendingSegmentDeletionWhenOutOfDiskSpace() {
    // given
    final Path firstSegment = directory.resolve("data").resolve("journal-1.log");
    final AtomicBoolean diskFull = new AtomicBoolean();
    final SegmentAllocator allocator =
        (channel, fd, segmentSize) -> {
          if (diskFull.get() && Files.exists(firstSegment)) {
            throw new OutOfDiskSpace("Disk is full until the compacted segment is deleted");
          }
          SegmentAllocator.posix(SegmentAllocator.noop()).allocate(channel, fd, segmentSize);
        };
    journalFactory = new TestJournalFactory("test", 2, allocator);
    journal =
        journalFactory.journal(
            journalFactory.segmentsManager(
                directory, CompletableFuture.delayedExecutor(200, TimeUnit.MILLISECONDS)));
    closeables.add(journal);
    for (int i = 0; i < 4; i++) {
      journal.append(journalFactory.entry());
    }
    journal.deleteUntil(3);
    diskFull.set(true);

    // when
    for (int i = 0; i < 2; i++) {
      journal.append(journalFactory.entry());
    }
    final var record = journal.append(journalFactory.entry());

    // then
    assertThat(record.index()).isEqualTo(7);
  }

  @Test
  void shouldNotCompactTheLastSegmentWhenNonExistingHigherIndex() {
    final int entryPerSegment = 2;
    journal = openJournal(entryPerSegment);
    final JournalReader reader = journal.openReader();

    // when
    long lastIndex = -1;
    for (int i = 0; i < entryPerSegment * 2; i++) {
      lastIndex = journal.append(i + 1, journalFactory.entry()).index();
    }
    assertThat(reader.hasNext()).isTrue();
    journal.deleteUntil(lastIndex + 1);

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(lastIndex - 1);
    reader.seekToFirst();
    assertThat(reader.next().index()).isEqualTo(lastIndex - 1);
  }

  @Test
  void shouldReturnCorrectFirstIndexAfterCompaction() {
    final int entryPerSegment = 2;
    journal = openJournal(2);

    // when
    long lastIndex = -1;
    for (int i = 0; i < entryPerSegment * 2; i++) {
      lastIndex = journal.append(i + 1, journalFactory.entry()).index();
    }
    journal.deleteUntil(lastIndex);

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(lastIndex - 1);
  }

  @Test
  void shouldWriteAndReadAfterTruncate() {
    journal = openJournal(2);
    final JournalReader reader = journal.openReader();

    // when
    final long first = journal.append(1, journalFactory.entry()).index();
    journal.append(2, journalFactory.entry());
    journal.deleteAfter(first - 1);
    final var lastRecord =
        journal.append(
            3, new DirectBufferWriter(new UnsafeBuffer("new".getBytes(StandardCharsets.UTF_8))));

    // then
    assertThat(first).isEqualTo(lastRecord.index());
    assertThat(reader.hasNext()).isTrue();
    assertThat(reader.next()).isEqualTo(lastRecord);
  }

  @Test
  void shouldAppendEntriesOfDifferentSizesOverSegmentSize() {
    // given
    journal = openJournal("1234567890", 1);
    final JournalReader reader = journal.openReader();

    // when
    final var firstRecord =
        journal.append(new DirectBufferWriter(new UnsafeBuffer("12345".getBytes())));
    final var secondRecord =
        journal.append(new DirectBufferWriter(new UnsafeBuffer("1234567".getBytes())));
    final var thirdRecord =
        journal.append(new DirectBufferWriter(new UnsafeBuffer("1234567890".getBytes())));

    // then
    assertThat(reader.next()).isEqualTo(firstRecord);
    assertThat(reader.next()).isEqualTo(secondRecord);
    assertThat(reader.next()).isEqualTo(thirdRecord);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldUpdateIndexMappingsAfterRestart() {
    // given
    final int entriesPerSegment = 10;
    journal = openJournal(entriesPerSegment);
    journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());
    final var indexBeforeClose = journal.getJournalIndex();

    // when
    journal.close();
    journal = openJournal(entriesPerSegment);

    // then
    final var firstIndexedPosition = 1;
    final var secondIndexedPosition = 2;
    final JournalIndex indexAfterRestart = journal.getJournalIndex();

    assertThat(indexAfterRestart.lookup(firstIndexedPosition).index()).isOne();
    assertThat(indexAfterRestart.lookup(secondIndexedPosition).index())
        .isEqualTo(secondIndexedPosition);
    assertThat(indexAfterRestart.lookup(firstIndexedPosition).position())
        .isEqualTo(indexBeforeClose.lookup(firstIndexedPosition).position());
    assertThat(indexAfterRestart.lookup(secondIndexedPosition).position())
        .isEqualTo(indexBeforeClose.lookup(secondIndexedPosition).position());
  }

  @Test
  void shouldNotUpdateIndexMappingsAfterRestartIfLastPositionIsInDescriptor() {
    // given
    final int entriesPerSegment = 2;
    journal = openJournal(entriesPerSegment);
    final var firstIndex = journal.append(1, journalFactory.entry()).index();
    journal.append(2, journalFactory.entry()).index();
    final var thirdIndex = journal.append(3, journalFactory.entry()).index();
    final JournalIndex indexBeforeRestart = journal.getJournalIndex();

    // when
    journal.close();
    journal = openJournal(entriesPerSegment);

    // then
    final JournalIndex indexAfterRestart = journal.getJournalIndex();

    assertThat(indexAfterRestart.lookup(firstIndex)).isNull();
    assertThat(indexAfterRestart.lookup(thirdIndex))
        .isEqualTo(indexBeforeRestart.lookup(thirdIndex));
  }

  @Test
  void shouldContinueAppendAfterDetectingPartiallyWrittenDescriptor() throws Exception {
    // given
    final Path dataFile = directory.resolve("data");
    Files.createDirectories(dataFile);
    Files.createFile(dataFile.resolve("journal-1.log"));

    // when
    journal = openJournal(10);
    final var reader = journal.openReader();
    final var record = journal.append(journalFactory.entry());

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(record.index());
    assertThat(journal.getLastIndex()).isEqualTo(record.index());
    assertThat(reader.next()).isEqualTo(record);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldContinueWritingAfterDetectingCorruptedDescriptorWithOutAckEntries() throws Exception {
    // given
    journal = openJournal(1);
    journal.close();
    final Path dataFile = directory.resolve("data");
    final Path logFile;
    try (final var stream = Files.list(dataFile)) {
      logFile =
          stream.filter(p -> p.getFileName().toString().endsWith(".log")).findFirst().orElseThrow();
    }
    LogCorrupter.corruptDescriptor(logFile);

    // when/then
    journal = openJournal(1);
    final var reader = journal.openReader();
    final var record = journal.append(journalFactory.entry());

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(record.index());
    assertThat(journal.getLastIndex()).isEqualTo(record.index());
    assertThat(reader.next()).isEqualTo(record);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldHandleCorruptionAtDescriptorWithSomeAckedEntries() throws Exception {
    // given
    journal = openJournal(1);
    final var firstRecord = (PersistedJournalRecord) journal.append(journalFactory.entry());
    final var copiedFirstRecord =
        new PersistedJournalRecord(
            firstRecord.metadata(),
            new RecordData(
                firstRecord.index(),
                firstRecord.asqn(),
                BufferUtil.cloneBuffer(firstRecord.data())),
            BufferUtil.cloneBuffer(firstRecord.serializedRecord()),
            firstRecord.size());
    journal.append(journalFactory.entry());

    // close the journal before corrupting the segment; since we "flush" when closing, we need to
    // restore the last flushed index to be before the first index of the second segment
    final var lastFlushedIndex = journal.getFirstSegment().lastIndex();
    journal.close();
    journalFactory.metaStore().storeLastFlushedIndex(lastFlushedIndex);

    final Path dataFile = directory.resolve("data");
    final Path logFile;
    try (final var stream = Files.list(dataFile)) {
      logFile =
          stream
              .filter(p -> p.getFileName().toString().endsWith("2.log"))
              .findFirst()
              .orElseThrow();
    }
    LogCorrupter.corruptDescriptor(logFile);

    // when/then
    journal = openJournal(1);
    final var reader = journal.openReader();
    final var lastRecord = journal.append(journalFactory.entry());

    // then
    assertThat(journal.getFirstIndex()).isEqualTo(copiedFirstRecord.index());
    assertThat(journal.getLastIndex()).isEqualTo(lastRecord.index());
    assertThat(reader.next()).isEqualTo(copiedFirstRecord);
    assertThat(reader.next()).isEqualTo(lastRecord);
    assertThat(reader.hasNext()).isFalse();
  }

  @Test
  void shouldNotDeleteSegmentFileImmediately() {
    // given
    journal = openJournal(2);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());
    final var reader = journal.openReader();
    reader.next();

    // when
    journal.reset(100);

    // then
    final Path logDirectory = directory.resolve("data");
    assertThat(logDirectory)
        .isDirectoryContaining(
            p -> SegmentFile.isDeletedSegmentFile(JOURNAL_NAME, p.getFileName().toString()))
        .isDirectoryContaining(p -> SegmentFile.isSegmentFile(JOURNAL_NAME, p));
  }

  @Test
  void shouldNotFailOnResetAndOpeningReaderConcurrently() throws InterruptedException {
    // given
    final var latch = new CountDownLatch(2);
    journal = openJournal(2);
    journal.append(journalFactory.entry());
    journal.append(journalFactory.entry());

    // when
    new Thread(
            () -> {
              journal.reset(100);
              latch.countDown();
            })
        .start();
    new Thread(
            () -> {
              journal.openReader();
              latch.countDown();
            })
        .start();

    // then
    assertThat(latch.await(1, TimeUnit.SECONDS)).isTrue();
  }

  // Regression test for https://github.com/camunda/camunda/issues/7962
  @Test
  void shouldNotFailOnDeleteAndOpeningReaderConcurrently() throws InterruptedException {
    // given
    final var latch = new CountDownLatch(2);
    journal = openJournal(2);
    for (int i = 0; i < 10; i++) {
      journal.append(journalFactory.entry());
    }
    final long indexToCompact = journal.append(journalFactory.entry()).index();

    // when
    new Thread(
            () -> {
              journal.deleteUntil(indexToCompact);
              latch.countDown();
            })
        .start();
    new Thread(
            () -> {
              journal.openReader();
              latch.countDown();
            })
        .start();

    // then
    assertThat(latch.await(1, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void shouldDeleteSegmentFileWhenReaderIsClosed() {
    // given
    journal = openJournal(2);
    journal.append(journalFactory.entry());
    final var reader = journal.openReader();
    journal.reset(100);

    // when
    reader.close();

    // then
    final Path logDirectory = directory.resolve("data");
    assertThat(logDirectory)
        .isDirectoryNotContaining(
            p -> SegmentFile.isDeletedSegmentFile(JOURNAL_NAME, p.getFileName().toString()))
        .isDirectoryContaining(p -> SegmentFile.isSegmentFile(JOURNAL_NAME, p));
  }

  @Test
  void shouldDeleteSegmentFileImmediatelyWhenThereAreNoReaders() {
    // given
    journal = openJournal(2);
    journal.append(journalFactory.entry());

    // when
    journal.reset(100);

    // then
    final Path logDirectory = directory.resolve("data");
    assertThat(logDirectory)
        .isDirectoryNotContaining(
            p -> SegmentFile.isDeletedSegmentFile(JOURNAL_NAME, p.getFileName().toString()))
        .isDirectoryContaining(p -> SegmentFile.isSegmentFile(JOURNAL_NAME, p));
  }

  @Test
  void shouldBeAbleToResetAgainWhileThePreviousFileIsNotDeleted() throws Exception {
    // given
    journal = openJournal(2);
    journal.append(journalFactory.entry());
    journal.openReader(); // Keep the reader opened so that the file is not deleted.
    journal.reset(100);
    journal.openReader(); // Keep the reader opened so that the file is not deleted.

    // when
    journal.reset(200);

    // then
    final Path logDirectory = directory.resolve("data");

    // there are two files deferred for deletion
    try (final var stream = Files.list(logDirectory)) {
      assertThat(
              stream
                  .filter(
                      p ->
                          SegmentFile.isDeletedSegmentFile(
                              JOURNAL_NAME, p.getFileName().toString()))
                  .toList())
          .hasSize(2);
    }
    // and only the current segment is left, besides the next one, which is pre-created on another
    // thread and may not exist yet
    try (final var stream = Files.list(logDirectory)) {
      assertThat(stream.filter(p -> SegmentFile.isSegmentFile(JOURNAL_NAME, p)).toList())
          .contains(journal.getFirstSegment().file().file())
          .hasSizeLessThanOrEqualTo(2);
    }
  }

  @Test
  void shouldReleaseReadLock() throws InterruptedException {
    // given
    final var latch = new CountDownLatch(1);
    journal = openJournal(5);

    // delete first segment so that it closes
    final var segment = journal.getFirstSegment();
    segment.delete();

    // expect
    assertThat(segment.isOpen()).isFalse();
    assertThatThrownBy(journal::openReader)
        .withFailMessage("Segment not open")
        .isInstanceOf(IllegalStateException.class);

    // when
    new Thread(
            () -> {
              journal.reset(100);
              latch.countDown();
            })
        .start();

    // then
    assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void shouldPreallocateSegmentFiles(final @TempDir Path tmpDir) {
    // given
    final var segmentSize = 4 * 1024 * 1024;
    final var builder =
        SegmentedJournal.builder(meterRegistry)
            .withSegmentAllocator(SegmentAllocator.defaultAllocator())
            .withMaxSegmentSize(segmentSize)
            .withDirectory(tmpDir)
            .withMetaStore(new MockJournalMetastore());
    final Path firstSegment;

    // when
    try (final var journal = builder.build()) {
      firstSegment = journal.getFirstSegment().file().file();
    }

    // then
    PosixPathAssert.assertThat(firstSegment).hasRealSize(segmentSize);
  }

  // This test fails on MAC OS. See issue: #12664
  @Test
  @DisabledOnOs(OS.MAC)
  void shouldNotPreallocateSegmentFiles(final @TempDir Path tmpDir) {
    // given
    final var segmentSize = 4 * 1024 * 1024;
    final var builder =
        SegmentedJournal.builder(meterRegistry)
            .withSegmentAllocator(SegmentAllocator.noop())
            .withMaxSegmentSize(segmentSize)
            .withDirectory(tmpDir)
            .withMetaStore(new MockJournalMetastore());
    final Path firstSegment;

    // when
    try (final var journal = builder.build()) {
      firstSegment = journal.getFirstSegment().file().file();
    }

    // then
    PosixPathAssert.assertThat(firstSegment).hasRealSizeLessThan(segmentSize);
  }

  @Test
  void shouldValidateAsqnBeforeCreatingNewSegment() {
    // given
    // one entry fits but not two
    journal = openJournal(1);
    journal.append(1, journalFactory.entry());

    // when/then
    Assertions.assertThatThrownBy(() -> journal.append(1, journalFactory.entry()))
        .isInstanceOf(InvalidAsqn.class);
    assertThat(journal.getFirstSegment()).isEqualTo(journal.getLastSegment());
  }

  @Test
  void shouldValidateAsqnWhenWritingToNewSegment() {
    // given
    // one entry fits but not two
    journal = openJournal(1);
    journal.append(1, journalFactory.entry());

    // when
    // force creation of new segment with an asqn ignore entry
    journal.append(ASQN_IGNORE, journalFactory.entry());

    // then
    // validation of the asqn should fail on the new segment as well
    Assertions.assertThatThrownBy(() -> journal.append(1, journalFactory.entry()))
        .isInstanceOf(InvalidAsqn.class);

    assertThat(journal.getFirstSegment()).isNotEqualTo(journal.getLastSegment());
  }

  @Test
  void shouldValidateAsqnWhenWritingAfterRestartOnSameSegment() {
    // given
    // one entry fits but not two
    final int entriesPerSegment = 5;
    journal = openJournal(entriesPerSegment);

    journal.append(1, journalFactory.entry());

    // when
    journal.close();
    journal = openJournal(entriesPerSegment);

    // then
    final SegmentedJournal finalJournal = journal;
    Assertions.assertThatThrownBy(() -> finalJournal.append(1, journalFactory.entry()))
        .isInstanceOf(InvalidAsqn.class);

    assertThat(journal.getFirstSegment()).isEqualTo(journal.getLastSegment());
  }

  @Test
  void shouldValidateAsqnWhenWritingAfterRestartOnNewSegmentWithOnlyAsqnIgnoreRecord() {
    // given
    // one entry fits but not two
    final int entriesPerSegment = 1;
    journal = openJournal(entriesPerSegment);

    journal.append(1, journalFactory.entry());

    // when
    // force creation of new segment with an asqn ignore entry
    journal.append(ASQN_IGNORE, journalFactory.entry());
    journal.close();

    // then
    try (final var reopenedJournal = openJournal(entriesPerSegment)) {
      Assertions.assertThatThrownBy(() -> reopenedJournal.append(1, journalFactory.entry()))
          .isInstanceOf(InvalidAsqn.class);
      assertThat(reopenedJournal.getFirstSegment()).isNotEqualTo(reopenedJournal.getLastSegment());
    }
  }

  @Test
  void shouldResetAsqnOnTruncateToLastAsqnOfPreviousSegment() {
    // given
    journal = openJournal(2);
    final long initalAsqn = journal.getFirstSegment().lastAsqn();
    journal.append(1, journalFactory.entry());

    // when
    journal.deleteAfter(journal.getFirstSegment().index() - 1);

    // then
    assertThat(journal.getFirstSegment().lastAsqn()).isEqualTo(initalAsqn);
    assertThat(journal.getFirstSegment()).isEqualTo(journal.getLastSegment());
  }

  @Test
  void shouldResetAsqnOnTruncateToLastAsqnOfPreviousSegmentWhenNewSegContainsAsqnIgnoreOnly() {
    // given
    journal = openJournal(2);
    journal.append(1, journalFactory.entry());
    final var expectedLastAsqn = journal.append(2, journalFactory.entry()).asqn();
    // write to second segment
    final var indexToTruncate = journal.append(-1, journalFactory.entry()).index();
    journal.append(3, journalFactory.entry());

    // when
    journal.deleteAfter(indexToTruncate);

    // then
    assertThat(journal.getLastSegment().lastAsqn()).isEqualTo(expectedLastAsqn);
  }

  @Test
  void shouldSuceedToAppendWithPreviousAsqnAfterTruncateToIndexOfPreviousSegment() {
    // given
    journal = openJournal(2);
    journal.append(1, journalFactory.entry());

    // when
    journal.deleteAfter(journal.getFirstSegment().index() - 1);

    // then
    journal.append(1, journalFactory.entry());
  }

  @Test
  void shouldResetAsqnOnTruncateToIndexWithinCurrentSegment() {
    // given
    journal = openJournal(2);
    final JournalRecord firstJournalRecord = journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());

    // when
    journal.deleteAfter(firstJournalRecord.index());

    // then
    assertThat(journal.getLastSegment().lastAsqn()).isEqualTo(firstJournalRecord.asqn());
  }

  @Test
  void shouldSucceedToAppendWithPreviousAsqnAfterTruncateToIndexWithinCurrentSegment() {
    // given
    journal = openJournal(2);
    final JournalRecord firstJournalRecord = journal.append(1, journalFactory.entry());
    journal.append(2, journalFactory.entry());

    // when
    journal.deleteAfter(firstJournalRecord.index());

    // then
    journal.append(2, journalFactory.entry());
  }

  // this test ensure that flushing is thread-safe w.r.t. write-exclusive methods such as
  // deleteUntil, deleteAfter, and reset
  @Test
  void shouldPreventWriteExclusiveOperationsWhileFlushing() {
    // given
    journalFactory = new TestJournalFactory("test", 2);
    final SortedMap<Long, FlushableSegment> sortedMap = new TreeMap<>();
    sortedMap.put(1L, new TestSegment(15, true));
    sortedMap.put(2L, new TestSegment(30, true));
    final var segments = spy(journalFactory.segmentsManager(directory));

    final var barrier = new Phaser(2);

    // intercept SegmentedJournalWriter construction to inject barrier
    try (final var ignored =
        Mockito.mockConstruction(
            SegmentedJournalWriter.class,
            Mockito.withSettings().defaultAnswer(Mockito.CALLS_REAL_METHODS),
            (mock, context) -> {
              doAnswer(
                      (invocation) -> {
                        barrier.arriveAndAwaitAdvance();
                        barrier.arriveAndAwaitAdvance();
                        /// get reference of private {@link
                        /// SegmentedJournalWriter#flush(Collection)}
                        /// to provide segments for flushing
                        final var method =
                            SegmentedJournalWriter.class.getDeclaredMethod(
                                "flush", Collection.class);
                        method.setAccessible(true);
                        return method.invoke(mock, sortedMap.values());
                      })
                  .when(mock)
                  .flush();

              doReturn(-1L).when(mock).getNextIndex();
            })) {
      journal = journalFactory.journal(segments);

      // when
      final var flushed = CompletableFuture.runAsync(CheckedRunnable.toUnchecked(journal::flush));

      // then
      barrier.arriveAndAwaitAdvance();
      assertThat(journal.rwlock().isReadLocked()).isTrue();
      barrier.arrive();
      assertThat(flushed).succeedsWithin(Duration.ofSeconds(5));
      assertThat(journalFactory.metaStore().loadLastFlushedIndex()).isEqualTo(30L);
    }
  }

  @Test
  void shouldFailWithOODForAsyncSegmentCreation() {
    // given
    journalFactory = new TestJournalFactory("test", 1, createFailingSegmentAllocator(3));
    journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    journal.append(1, journalFactory.entry()); // first segment
    journal.append(2, journalFactory.entry()); // second segment - after this we are creating async

    // when - then
    assertThatThrownBy(() -> journal.append(3, journalFactory.entry()))
        .isInstanceOf(OutOfDiskSpace.class)
        .hasMessage("Nope, no free space.");
    assertThatThrownBy(() -> journal.append(4, journalFactory.entry()))
        .isInstanceOf(OutOfDiskSpace.class)
        .hasMessage("Nope, no free space.");
  }

  @Test
  void shouldCloseSegmentsWhileHoldingWriteLock() {
    // given
    journalFactory = new TestJournalFactory("test", 2);
    final var segments = spy(journalFactory.segmentsManager(directory));
    final var barrier = new Phaser(2);
    doAnswer(
            invocation -> {
              barrier.arriveAndAwaitAdvance(); // signal we are inside segments.close()
              barrier.arriveAndAwaitAdvance(); // wait for the test to inspect the lock
              return invocation.callRealMethod();
            })
        .when(segments)
        .close();
    journal = journalFactory.journal(segments);
    journal.append(journalFactory.entry());

    // when
    final var closed = CompletableFuture.runAsync(() -> journal.close());

    // then
    barrier.arriveAndAwaitAdvance();
    assertThat(journal.rwlock().isWriteLocked()).isTrue();
    assertThat(journal.rwlock().tryReadLock())
        .describedAs("a reader cannot acquire the read lock while close() unmaps segments")
        .isZero();
    barrier.arrive();
    assertThat(closed).succeedsWithin(Duration.ofSeconds(5));
  }

  @Test
  void shouldRejectAppendAfterClose() {
    // given
    journalFactory = new TestJournalFactory("test", 2);
    journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    journal.append(1, journalFactory.entry());
    journal.close();

    // when - then
    assertThatThrownBy(() -> journal.append(2, journalFactory.entry()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("journal not open");
    assertThatThrownBy(() -> journal.append(journalFactory.entry()))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("journal not open");
    assertThatThrownBy(() -> journal.append(1L, "data".getBytes(StandardCharsets.UTF_8)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessage("journal not open");
  }

  // A leader flushes only on commit, so its uncommitted tail can span a segment boundary. When it
  // becomes a follower and the new leader's log differs after an entry in the newer segment, the
  // truncation keeps the unflushed entries before it. They must be flushed like any other entry:
  // after a crash, everything up to the truncation index has to be on disk.
  @Test
  void shouldNotLoseUnflushedEntriesBeforeTruncationIntoNewerSegmentOnCrash() throws Exception {
    // given - a crash keeps only what was flushed: the segments each flush forces are copied to a
    // separate directory (a file read sees the mapped writes), and the journal restarts from there
    journalFactory = new TestJournalFactory("test", 5);
    final var flushed = directory.resolve("flushed");
    Files.createDirectories(flushed.resolve("data"));
    final var segments = spy(journalFactory.segmentsManager(directory));
    doAnswer(
            invocation -> {
              final var tail = (SortedMap<?, ?>) invocation.callRealMethod();
              for (final var segment : tail.values()) {
                final var file = ((Segment) segment).file().file();
                Files.copy(
                    file,
                    flushed.resolve("data").resolve(file.getFileName()),
                    StandardCopyOption.REPLACE_EXISTING);
              }
              return tail;
            })
        .when(segments)
        .getTailSegments(anyLong());
    journal = journalFactory.journal(segments);
    closeables.add(journal);

    // entries 1-7 are flushed: segment 1 holds 1-5, segment 2 holds 6-7
    for (int i = 0; i < 7; i++) {
      journal.append(journalFactory.entry());
    }
    journal.flush();
    // as a leader, 8-12 are appended without flushing: 8-10 in segment 2, 11-12 in segment 3
    for (int i = 0; i < 5; i++) {
      journal.append(journalFactory.entry());
    }

    // when - the new leader's log differs after 11, so the follower truncates and flushes
    journal.deleteAfter(11);
    journal.flush();

    // then - after a crash, the journal restarts with every entry up to 11
    final var restartFactory = new TestJournalFactory("test", 5);
    restartFactory
        .metaStore()
        .storeLastFlushedIndex(journalFactory.metaStore().loadLastFlushedIndex());
    final var restarted = restartFactory.journal(restartFactory.segmentsManager(flushed));
    closeables.add(restarted);
    assertThat(restarted.getLastIndex()).isEqualTo(11);
  }

  @Test
  void shouldFailEveryFlushAfterFailingToSyncNewSegment() {
    // given - preparing the second segment fails to sync, e.g. the zeroes written to allocate it
    final var allocations = new AtomicInteger();
    final var error = new SyncFailed("Failed to sync", new IOException("Input/output error"));
    journalFactory =
        new TestJournalFactory(
            "test",
            1,
            (channel, fd, size) -> {
              if (allocations.incrementAndGet() > 1) {
                throw error;
              }
            });
    journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    closeables.add(journal);
    journal.append(journalFactory.entry());

    // when - the next append needs the second segment
    final var thrown = catchThrowable(() -> journal.append(journalFactory.entry()));

    // then - the segment is not created again, and the journal is never flushed again
    assertThat(thrown).isSameAs(error);
    assertThat(allocations).hasValue(2);
    assertThatThrownBy(journal::flush).isInstanceOf(FlushException.class).hasCause(error);
  }

  @Test
  void shouldRejectWritesAfterFailedSync() {
    // given - preparing the second segment fails to sync
    final var error = new SyncFailed("Failed to sync", new IOException("Input/output error"));
    final var allocations = new AtomicInteger();
    journalFactory =
        new TestJournalFactory(
            "test",
            1,
            (channel, fd, size) -> {
              if (allocations.incrementAndGet() > 1) {
                throw error;
              }
            });
    journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    closeables.add(journal);
    journal.append(journalFactory.entry());
    assertThatThrownBy(() -> journal.append(journalFactory.entry())).isSameAs(error);

    // when - nothing written now could be persisted
    final var append = catchThrowable(() -> journal.append(journalFactory.entry()));
    final var deleteAfter = catchThrowable(() -> journal.deleteAfter(0));
    final var reset = catchThrowable(() -> journal.reset(10));

    // then
    assertThat(List.of(append, deleteAfter, reset))
        .allSatisfy(thrown -> assertThat(thrown).isInstanceOf(SyncFailed.class).hasCause(error));
    assertThat(journal.getLastIndex()).isOne();
  }

  private SegmentedJournal openJournal(final int entriesPerSegment) {
    return openJournal("test", entriesPerSegment);
  }

  private double pendingSegmentDeletions() {
    return journalFactory
        .meterRegistry()
        .get(JournalMetricsDoc.PENDING_SEGMENT_DELETIONS.getName())
        .gauge()
        .value();
  }

  /** An entry with custom data, of the same size as {@link TestJournalFactory#entry()}. */
  private DirectBufferWriter entry(final String data) {
    return new DirectBufferWriter(BufferUtil.wrapString(data));
  }

  private SegmentedJournal openJournal(
      final int entriesPerSegment, final Executor deletionExecutor) {
    journalFactory = new TestJournalFactory(entriesPerSegment);
    final var journal =
        journalFactory.journal(journalFactory.segmentsManager(directory, deletionExecutor));
    closeables.add(journal);
    return journal;
  }

  private SegmentedJournal openJournal(final String data, final int entriesPerSegment) {
    journalFactory = new TestJournalFactory(data, entriesPerSegment);
    final var journal = journalFactory.journal(journalFactory.segmentsManager(directory));
    closeables.add(journal);
    return journal;
  }

  /**
   * Creates a segment allocator, which should fail after the given segments count has been reached.
   * Failing will be done via throwing an OutOfDiskException.
   *
   * @param failAtSegmentCount the count which should be reached, until a OOD exception is thrown.
   * @return the failing segment allocator
   */
  private SegmentAllocator createFailingSegmentAllocator(final int failAtSegmentCount) {
    final AtomicInteger segmentCount = new AtomicInteger(0);
    return (channel, fd, segmentSize) -> {
      if (segmentCount.incrementAndGet() >= failAtSegmentCount) {
        throw new OutOfDiskSpace("Nope, no free space.");
      } else {
        SegmentAllocator.posix(SegmentAllocator.noop()).allocate(channel, fd, segmentSize);
      }
    };
  }
}
