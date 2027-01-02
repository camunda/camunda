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
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import io.camunda.zeebe.backup.api.ForwardingObjectStore;
import io.camunda.zeebe.backup.api.InMemoryObjectStore;
import io.camunda.zeebe.backup.api.ObjectStore;
import io.camunda.zeebe.backup.api.StoredObject;
import io.camunda.zeebe.backup.common.BackupCompressionBudget;
import io.camunda.zeebe.backup.common.BackupCompressor;
import io.camunda.zeebe.backup.common.BackupSegmentMetadataKeys;
import io.camunda.zeebe.backup.common.TracingObjectStore;
import io.camunda.zeebe.backup.log.BackupLogException;
import io.camunda.zeebe.backup.log.BackupLogView;
import io.camunda.zeebe.backup.segment.BackupSegment;
import io.camunda.zeebe.backup.segment.BackupSegmentFooter;
import io.camunda.zeebe.backup.segment.BackupSegmentKey;
import io.camunda.zeebe.backup.segment.BackupSegmentWriter;
import io.camunda.zeebe.backup.segment.HistoryManifest;
import io.camunda.zeebe.backup.segment.IndexRange;
import io.camunda.zeebe.backup.segment.LogId;
import io.camunda.zeebe.backup.upload.HistorySupplier.HistoryInfo;
import io.camunda.zeebe.backup.upload.LogUploader.InitialUploadStart;
import io.camunda.zeebe.backup.upload.LogUploader.Options;
import io.camunda.zeebe.backup.upload.LogUploader.UploadResult;
import io.camunda.zeebe.journal.JournalReader;
import io.camunda.zeebe.journal.JournalRecord;
import io.camunda.zeebe.util.buffer.BufferUtil;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.opentelemetry.api.OpenTelemetry;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;
import io.opentelemetry.sdk.testing.junit5.OpenTelemetryExtension;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.time.InstantSource;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.LongStream;
import net.jqwik.api.Arbitraries;
import net.jqwik.api.Arbitrary;
import net.jqwik.api.ForAll;
import net.jqwik.api.Property;
import net.jqwik.api.Provide;
import net.jqwik.api.Tuple;
import org.agrona.DirectBuffer;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

final class LogUploaderTest {

  private static final String CLUSTER_ID = "cluster-test";
  private static final String TENANT_ID = "default";
  private static final int PARTITION_ID = 1;
  private static final LogId LOG_ID = new LogId(CLUSTER_ID, TENANT_ID, PARTITION_ID);
  private static final UUID HISTORY_ID =
      DeterministicHistorySupplier.historyId(CLUSTER_ID, TENANT_ID);

  /** Shared by every test; idle workers exit after the keep-alive, so it is never closed. */
  private static final BackupCompressor COMPRESSOR =
      BackupCompressor.create(
          BackupCompressionBudget.withConcurrency(4), () -> null, 4, "log-uploader-test-");

  @TempDir Path dir;

  @Test
  void shouldDeferUploadUntilClusterIdIsAvailable() {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 1);
    final var clusterId = new AtomicReference<Optional<String>>(Optional.empty());
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(5_000L));
    final var uploader =
        uploader(store, journal)
            .history(new DeterministicHistorySupplier(clusterId::get, TENANT_ID))
            .metrics(metrics)
            .build();

    // when
    final var deferred = uploader.uploadUpTo(Long.MAX_VALUE);

    // then - no store writes, but the backlog is reported
    assertThat(deferred).isEqualTo(UploadResult.Deferred.INSTANCE);
    assertThat(store.list("", null, 100)).isEmpty();
    assertThat(metrics.lagBytes()).isGreaterThan(0L);

    // when
    clusterId.set(Optional.of(CLUSTER_ID));
    final var uploaded = upload(uploader, Long.MAX_VALUE);

    // then
    assertThat(uploaded.objectsWritten()).isEqualTo(1);
    assertThat(uploaded.position())
        .isEqualTo(UploadedPosition.of(HISTORY_ID.toString(), 1L, 1L, true));
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
  }

  @Test
  void shouldWriteHistoryManifestOnceAndSkipNoOpTicks() throws IOException {
    // given
    final var store = new HookedStore(new InMemoryObjectStore());
    final var journal = FakeJournal.withApplications(1, 2);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader = uploader(store, journal).listener(broadcasts::add).build();

    // when - initial upload, idle tick, then one more appended entry
    final var first = upload(uploader, Long.MAX_VALUE);
    final int putsAfterFirst = store.puts.get();
    final var idle = uploader.uploadUpTo(Long.MAX_VALUE);
    final int putsAfterIdle = store.puts.get();
    journal.appendApplications(3, 3);
    final var second = upload(uploader, Long.MAX_VALUE);

    // then - one manifest and one segment, no writes when idle, then only one more segment
    assertThat(putsAfterFirst).isEqualTo(2);
    assertThat(idle).isEqualTo(new UploadResult.UpToDate(2L));
    assertThat(putsAfterIdle).isEqualTo(2);
    assertThat(store.puts).hasValue(3);
    assertThat(broadcasts).containsExactly(first.position(), second.position());
    assertThat(second.position().index()).isEqualTo(3L);
    assertThat(second.position().position()).hasValue(3L);
    final var manifest =
        HistoryManifest.fromJson(store.get(LOG_ID.historyManifestKey(HISTORY_ID)).orElseThrow());
    assertThat(manifest.historyId()).isEqualTo(HISTORY_ID);
    assertThat(manifest.partitionId()).isEqualTo(PARTITION_ID);
    assertThat(manifest.createdAt()).isEqualTo(DeterministicHistorySupplier.FIXED_CREATED_AT);
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L);
  }

  @Test
  void shouldCutChunksAtMaxObjectBytesEndingOnApplicationEntry() throws IOException {
    // given - a size cap just above entry 1 is crossed on the non-application entry 2, so the
    // object continues through the application entry 3
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L, 400);
    journal.appendInitial(2);
    journal.appendApplication(3, 11, 2_000L, 400);
    journal.appendApplication(4, 12, 3_000L, 400);
    final int cap = journal.entrySize(1) + 1;
    final var uploader =
        uploader(store, journal)
            .options(Options.DEFAULT.withMaxObjectBytes(cap).withMaxFrameBytes(cap))
            .build();

    // when
    final var result = upload(uploader, Long.MAX_VALUE);

    // then
    final var segments = store.list(LOG_ID.segmentsPrefix(HISTORY_ID), null, 100);
    assertThat(result.objectsWritten()).isEqualTo(2);
    assertThat(result.compressedBytes())
        .isEqualTo(segments.stream().mapToLong(StoredObject::size).sum());
    assertThat(segments)
        .extracting(o -> BackupSegmentKey.parse(o.key()).lastIndex())
        .containsExactly(3L, 4L);
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 4L);
  }

  @ParameterizedTest
  @CsvSource({"1000000, false", "1000008, false", "1000000, true", "1000008, true"})
  void shouldSplitAtFrameIndexBudgetBeforeReachingObjectSizeLimit(
      final int encodedBytes, final boolean lookAhead) throws IOException {
    // given - a one-byte frame target gives a 1,000,000-byte encoded budget
    // Eight entries keep the padding adjustment aligned to the journal's 8-byte boundary.
    final var store = new InMemoryObjectStore();
    final int padding = 125_000;
    final var journal = FakeJournal.withApplications(1, 6, padding);
    if (lookAhead) {
      journal.appendInitial(7);
    } else {
      journal.appendApplication(7, 7, 7_000L, padding);
    }
    final int unadjustedSize =
        7 * journal.entrySize(1)
            + journal.entrySize(7)
            + 8 * BackupSegmentWriter.ENTRY_HEADER_LENGTH;
    final long position = lookAhead ? 7 : 8;
    journal.appendApplication(8, position, 8_000L, padding + (encodedBytes - unadjustedSize));
    journal.appendApplication(9, position + 1, 9_000L);
    final var uploader =
        uploader(store, journal).options(Options.DEFAULT.withMaxFrameBytes(1)).build();

    // when
    final var result = upload(uploader, Long.MAX_VALUE);

    // then
    assertThat(result.objectsWritten()).isEqualTo(2);
    assertThat(store.list(LOG_ID.segmentsPrefix(HISTORY_ID), null, 100))
        .extracting(o -> BackupSegmentKey.parse(o.key()).lastIndex())
        .containsExactly(8L, 9L);
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L);
  }

  @Test
  void shouldSplitTrailingNonApplicationEntriesIntoSeparateRecordlessSegment() throws IOException {
    // given - [App(1), Initial(2), Initial(3)]
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 100L, 1_000L, 300);
    journal.appendInitial(2);
    journal.appendInitial(3);

    // when
    final var result = upload(uploader(store, journal).build(), Long.MAX_VALUE);

    // then - [1] ends on the application entry, [2..3] is a separate recordless segment
    assertThat(result.objectsWritten()).isEqualTo(2);
    assertThat(result.position().index()).isEqualTo(3L);
    assertThat(result.position().position()).hasValue(100L);
    final var footers = footers(store);
    assertThat(footers).hasSize(2);
    assertThat(footers.get(0).indices().first()).isEqualTo(1L);
    assertThat(footers.get(0).indices().last()).isEqualTo(1L);
    assertThat(footers.get(0).positions()).isPresent();
    assertThat(footers.get(1).indices().first()).isEqualTo(2L);
    assertThat(footers.get(1).indices().last()).isEqualTo(3L);
    assertThat(footers.get(1).positions()).isEmpty();
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L);
  }

  @Test
  void shouldBoundRawFrameReadersAcrossPartitionsSharingOneCompressionBudget() throws Exception {
    // given - C=1 allows one frame being prepared alongside one being compressed
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var journal = FakeJournal.withApplications(1, 2);
    final var readers = new AtomicInteger();
    final var threads = new ArrayList<Thread>();
    final var uploads = new ArrayList<FutureTask<BackupSegmentUploader.UploadedSegment>>();
    try (final var first = BackupCompressor.create(budget, () -> null, 1, "first-");
        final var second = BackupCompressor.create(budget, () -> null, 1, "second-")) {
      // when - the only compression permit is busy and three uploads compete to stage frames
      first.compress(
          () -> {
            for (final var compressor : List.of(first, first, second)) {
              final var uploader =
                  new BackupSegmentUploader(
                      new InMemoryObjectStore(), compressor, dir, Options.DEFAULT);
              final var reader =
                  new ForwardingJournalReader(journal.openReader()) {
                    @Override
                    public JournalRecord next() {
                      // The first record is borrowed. Reading the second requires a buffered copy.
                      if (getNextIndex() == 2) {
                        readers.incrementAndGet();
                      }
                      return super.next();
                    }
                  };
              final var upload =
                  new FutureTask<>(
                      () ->
                          uploader.upload(reader, 1, 2, LOG_ID, HISTORY_ID, OptionalLong.empty()));
              uploads.add(upload);
              threads.add(Thread.ofPlatform().start(upload));
            }
            awaitCondition(
                () -> threads.stream().allMatch(t -> t.getState() == Thread.State.WAITING));

            // then - only two frames are buffered, even across different compressors
            assertThat(readers).hasValue(2);
            return null;
          });
      for (final var upload : uploads) {
        assertThat(upload.get(5, TimeUnit.SECONDS).footer().indices().last()).isEqualTo(2);
      }
    }
  }

  @Test
  void shouldLetHotUploadFinishWhileBothColdReadersPayForMidFrameLookahead() throws Exception {
    // given - C=1, two frames of two records each. Entry 2 triggers a scan through entry 4.
    final var journal = FakeJournal.withApplications(1, 1);
    journal.appendInitial(2);
    journal.appendApplication(3, 2, 3_000L);
    journal.appendApplication(4, 3, 4_000L);
    final int frameBytes = BackupSegmentWriter.ENTRY_HEADER_LENGTH + journal.entrySize(1) + 1;
    final var paused = new CountDownLatch(2);
    final var resume = new CompletableFuture<Void>();
    class ColdReader extends ForwardingJournalReader implements PacedJournalReader {
      private final List<Integer> charges = new ArrayList<>();
      private int pending;

      ColdReader() {
        super(journal.openReader());
      }

      @Override
      public JournalRecord next() {
        final var record = super.next();
        pending += record.serializedRecord().capacity();
        return record;
      }

      @Override
      public void settlePacing() {
        charges.add(pending);
        pending = 0;
        if (charges.size() == 2) {
          paused.countDown();
          resume.join();
        }
      }
    }
    try (final var compressor = singleWorkerCompressor("pacing-");
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var readers = List.of(new ColdReader(), new ColdReader());
      final var uploads = new ArrayList<Future<BackupSegmentUploader.UploadedSegment>>();
      try {
        for (final var reader : readers) {
          final var cold =
              new BackupSegmentUploader(
                  new InMemoryObjectStore(),
                  compressor,
                  dir,
                  Options.DEFAULT.withMaxFrameBytes(frameBytes));
          uploads.add(
              executor.submit(
                  () -> cold.upload(reader, 1, 4, LOG_ID, HISTORY_ID, OptionalLong.empty())));
        }
        assertThat(paused.await(5, TimeUnit.SECONDS)).isTrue();

        // when / then - the hot upload still has a frame permit
        final var hot =
            new BackupSegmentUploader(new InMemoryObjectStore(), compressor, dir, Options.DEFAULT);
        assertThat(
                executor.submit(
                    () ->
                        hot.upload(
                            journal.openReader(), 1, 1, LOG_ID, HISTORY_ID, OptionalLong.empty())))
            .succeedsWithin(Duration.ofSeconds(5));
      } finally {
        resume.complete(null);
      }
      for (final var upload : uploads) {
        assertThat(upload).succeedsWithin(Duration.ofSeconds(5));
      }
      // Charge the scan and replay, including the last record before the reader closes.
      for (final var reader : readers) {
        assertThat(reader.charges)
            .containsExactly(
                journal.entrySize(1),
                2 * (journal.entrySize(2) + journal.entrySize(3)) + journal.entrySize(4),
                journal.entrySize(4));
      }
    }
  }

  @Test
  void shouldLetHotUploadProceedDuringLookaheadBetweenFrames() throws Exception {
    // given - the first entry fills the frame exactly, releasing its slot before lookahead
    final var journal = FakeJournal.withApplications(1, 1);
    final int frameBytes = BackupSegmentWriter.ENTRY_HEADER_LENGTH + journal.entrySize(1);
    journal.appendInitial(2);
    journal.appendInitial(3);
    final var scanning = new CountDownLatch(1);
    final var resume = new CompletableFuture<Void>();
    final var coldReader =
        new ForwardingJournalReader(journal.openReader()) {
          @Override
          public JournalRecord next() {
            if (getNextIndex() == 3) {
              scanning.countDown();
              resume.join();
            }
            return super.next();
          }
        };
    try (final var compressor = singleWorkerCompressor("frame-");
        final var executor = Executors.newVirtualThreadPerTaskExecutor()) {
      final var cold =
          new BackupSegmentUploader(
              new InMemoryObjectStore(),
              compressor,
              dir,
              Options.DEFAULT.withMaxFrameBytes(frameBytes));
      final var hot =
          new BackupSegmentUploader(new InMemoryObjectStore(), compressor, dir, Options.DEFAULT);
      final var upload =
          executor.submit(
              () -> cold.upload(coldReader, 1, 3, LOG_ID, HISTORY_ID, OptionalLong.empty()));
      try {
        assertThat(scanning.await(5, TimeUnit.SECONDS)).isTrue();
        // when - the hot upload needs the remaining slot
        compressor.withRawFrameBuffer(
            () -> {
              final var result =
                  executor.submit(
                      () ->
                          hot.upload(
                              journal.openReader(),
                              1,
                              1,
                              LOG_ID,
                              HISTORY_ID,
                              OptionalLong.empty()));
              // then - no need to unblock the cold reader
              assertThat(result).succeedsWithin(Duration.ofSeconds(5));
              return true;
            });
      } finally {
        resume.complete(null);
      }
      assertThat(upload).succeedsWithin(Duration.ofSeconds(5));
    }
  }

  @Test
  void shouldRewindOnlyOnceForAlternatingEntriesAcrossFrames() throws IOException {
    // given
    final var journal = FakeJournal.withApplications(1, 1);
    for (int i = 2; i <= 200; i += 2) {
      journal.appendInitial(i);
      journal.appendApplication(i + 1, i / 2 + 1, (i + 1) * 1_000L);
    }
    journal.appendInitial(202);
    final var seeks = new AtomicInteger();
    final var reader =
        new ForwardingJournalReader(journal.openReader()) {
          @Override
          public long seek(final long index) {
            seeks.incrementAndGet();
            return super.seek(index);
          }
        };
    final var uploader =
        new BackupSegmentUploader(
            new InMemoryObjectStore(), COMPRESSOR, dir, Options.DEFAULT.withMaxFrameBytes(1024));

    // when
    final var uploaded = uploader.upload(reader, 1, 202, LOG_ID, HISTORY_ID, OptionalLong.empty());

    // then
    assertThat(seeks).hasValue(1);
    assertThat(uploaded.footer().indices().last()).isEqualTo(201);
    assertThat(reader.getNextIndex()).isEqualTo(202);
  }

  @Test
  void shouldFinishAlreadyFlushedOversizedEntryWithoutCopyingTrailingPayload() throws IOException {
    // given - the first entry alone flushes a frame, so the final batch is empty
    final var journal = FakeJournal.withApplications(1, 1, 256 * 1024);
    journal.appendInitial(2);
    final var payload = mock(DirectBuffer.class);
    when(payload.capacity()).thenReturn(journal.entrySize(2));
    final var reader =
        new ForwardingJournalReader(journal.openReader()) {
          @Override
          public JournalRecord next() {
            final var entry = super.next();
            if (entry.index() == 1) {
              return entry;
            }
            final var trailing = mock(JournalRecord.class);
            when(trailing.index()).thenReturn(entry.index());
            when(trailing.data()).thenReturn(entry.data());
            when(trailing.serializedRecord()).thenReturn(payload);
            return trailing;
          }
        };
    final var store = new InMemoryObjectStore();
    final var uploader =
        new BackupSegmentUploader(store, COMPRESSOR, dir, Options.DEFAULT.withMaxFrameBytes(1024));

    // when
    uploader.upload(reader, 1, 2, LOG_ID, HISTORY_ID, OptionalLong.empty());

    // then
    verify(payload, never()).getBytes(anyInt(), any(byte[].class));
    assertThat(reader.getNextIndex()).isEqualTo(2);
    assertThat(uploadedIndices(store)).containsExactly(1L);
  }

  @Test
  void shouldStopLookaheadAtHardObjectCap() throws IOException {
    // given - the next application entry comes after twice the object target
    final var journal = FakeJournal.withApplications(1, 1);
    for (long i = 2; i <= 20; i++) {
      journal.appendInitial(i);
    }
    journal.appendApplication(21, 2, 21_000L);
    final var options = Options.DEFAULT.withMaxObjectBytes(journal.entrySize(1) + 1);
    final var uploader =
        new BackupSegmentUploader(new InMemoryObjectStore(), COMPRESSOR, dir, options);

    // when
    try (final var reader = journal.openReader()) {
      final var uploaded = uploader.upload(reader, 1, 21, LOG_ID, HISTORY_ID, OptionalLong.empty());

      // then
      assertThat(uploaded.footer().indices().last()).isOne();
      assertThat(reader.getNextIndex()).isEqualTo(2);
    }
  }

  @Test
  void shouldRejectIncompleteReplayIfCompactionRemovesTheNextApplicationEntry() {
    // given - the run at 2 belongs to this object, but replay loses the application at 3
    final var reader = compactDuringReplay(4);
    final var store = new InMemoryObjectStore();
    final var uploader = new BackupSegmentUploader(store, COMPRESSOR, dir, Options.DEFAULT);

    // when / then - never publish a mixed object with trailing non-application entries
    assertThatThrownBy(
            () -> uploader.upload(reader, 1, 3, LOG_ID, HISTORY_ID, OptionalLong.empty()))
        .isInstanceOf(JournalHeadMovedException.class);
    assertThat(store.list("", null, 10)).isEmpty();
  }

  @Test
  void shouldResumeReplayWhenCompactionRetainsTheNextApplicationAtTheHead() throws IOException {
    // given - compaction deletes the reader's segment but not the next entry
    final var reader = compactDuringReplay(3);
    final var store = new InMemoryObjectStore();
    final var uploader = new BackupSegmentUploader(store, COMPRESSOR, dir, Options.DEFAULT);

    // when
    uploader.upload(reader, 1, 3, LOG_ID, HISTORY_ID, OptionalLong.empty());

    // then
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L);
  }

  private static JournalReader compactDuringReplay(final long newHead) {
    final var journal = FakeJournal.withApplications(1, 1);
    journal.appendInitial(2);
    journal.appendApplication(3, 2, 3_000L);
    journal.appendApplication(4, 3, 4_000L);
    return new ForwardingJournalReader(journal.openReader()) {
      private boolean replay;
      private boolean deleted;

      @Override
      public long seek(final long index) {
        replay = index == 2;
        return super.seek(index);
      }

      @Override
      public JournalRecord next() {
        final var record = super.next();
        if (replay && record.index() == 2) {
          journal.compactBefore(newHead);
          deleted = true;
        }
        return record;
      }

      @Override
      public boolean hasNext() {
        return !deleted && super.hasNext();
      }

      @Override
      public long seekToFirst() {
        deleted = false;
        return super.seekToFirst();
      }
    };
  }

  @Test
  void shouldFlushFramesWhenReplayingInteriorNonApplicationEntries() throws IOException {
    // given - non-application entries 2..10 exceed the frame size once an application entry
    // follows them
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 10, 1_000L, 40);
    for (long i = 2; i <= 10; i++) {
      journal.appendInitial(i);
    }
    journal.appendApplication(11, 11, 11_000L, 40);
    final var workerPrefix = "checked-" + UUID.randomUUID() + "-";
    final var compressor = singleWorkerCompressor(workerPrefix);
    final var readInsideCompression = new AtomicBoolean(false);
    final var uploader =
        uploader(store, journal)
            .readers(() -> compressionCheckingReader(journal, workerPrefix, readInsideCompression))
            .compressor(compressor)
            .options(Options.DEFAULT.withMaxObjectBytes(16 * 1024).withMaxFrameBytes(250))
            .build();

    // when
    final UploadResult.Uploaded uploaded;
    try (compressor) {
      uploaded = upload(uploader, 11L);
    }

    // then
    assertThat(uploaded.position().index()).isEqualTo(11L);
    assertThat(readInsideCompression).isFalse();
    assertThat(uploadedIndices(store))
        .containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L, 11L);
  }

  @Test
  void shouldNeverReadJournalOrCallStoreInsideCompression() {
    // given
    final var workerPrefix = "checked-" + UUID.randomUUID() + "-";
    final var compressor = singleWorkerCompressor(workerPrefix);
    final var journal = new FakeJournal();
    for (long i = 1; i <= 6; i++) {
      journal.appendApplication(i, i, i * 1_000L, 400);
    }
    final var storeIoInsideCompression = new AtomicBoolean(false);
    final var readInsideCompression = new AtomicBoolean(false);
    final var store = new HookedStore(new InMemoryObjectStore());
    store.beforeWrite =
        () -> storeIoInsideCompression.compareAndSet(false, isCompressorWorker(workerPrefix));
    final var uploader =
        uploader(store, journal)
            .readers(() -> compressionCheckingReader(journal, workerPrefix, readInsideCompression))
            .compressor(compressor)
            .options(
                Options.DEFAULT
                    .withMaxObjectBytes(1_200)
                    .withMaxFrameBytes(500)
                    .withSpillThresholdBytes(128))
            .build();

    // when
    final UploadResult.Uploaded result;
    try (compressor) {
      result = upload(uploader, Long.MAX_VALUE);
      assertThat(compressorWorkerExists(workerPrefix)).isTrue();
    }

    // then
    assertThat(result.objectsWritten()).isGreaterThanOrEqualTo(2);
    assertThat(readInsideCompression).isFalse();
    assertThat(storeIoInsideCompression).isFalse();
    assertThat(dir.resolve("scratch")).isEmptyDirectory();
  }

  @Test
  void shouldHonorInitialStartIndexWhenProgressAndStoreAreEmpty() throws IOException {
    // given - last confirmed checkpoint at index 3
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);

    // when
    final var result = upload(uploader(store, journal).checkpoint(3L).build(), Long.MAX_VALUE);

    // then
    assertThat(result.position().index()).isEqualTo(5L);
    assertThat(result.position().position()).hasValue(5L);
    assertThat(uploadedIndices(store)).containsExactly(3L, 4L, 5L);
  }

  @Test
  void shouldStartUploadsFromScratchAtUploadStartBeforeConfirmedCheckpoint() throws IOException {
    // given - the journal holds 51..125 after a snapshot at 50; the confirmed checkpoint is at 120,
    // but uploads start right after the snapshot
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(51, 125);
    final var uploader =
        uploader(store, journal).initialStart(new InitialUploadStart(51L, 120L)).build();

    // when
    final var result = upload(uploader, 125L);

    // then
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
    assertThat(uploadedIndices(store)).first().isEqualTo(51L);
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldNotVerifyRecoveredTailWithoutValidHistory(final boolean missing) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    uploader(store, journal).progress(FileUploadProgress.open(dir)).build().uploadUpTo(5L);
    final var key = LOG_ID.historyManifestKey(HISTORY_ID);
    store.delete(key);
    if (!missing) {
      store.put(
          key,
          HistoryManifest.root(UUID.randomUUID(), LOG_ID.partitionId(), Instant.EPOCH).toJson());
    }
    final var progress = FileUploadProgress.open(dir);
    final var restarted = uploader(store, journal).progress(progress).build();

    // when / then
    assertThatThrownBy(() -> restarted.uploadUpTo(5L)).isInstanceOf(BackupLogException.class);
    assertThat(progress.verified()).isEmpty();
  }

  @Test
  void shouldReportBacklogWhenCheckpointLookupFails() {
    // given
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(5_000L));
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 2))
            .initialStart(
                () -> {
                  throw new IllegalStateException("checkpoint LIST failed");
                })
            .metrics(metrics)
            .build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(2L)).hasMessage("checkpoint LIST failed");
    assertThat(metrics.lagBytes()).isPositive();
    assertThat(metrics.heldLogBytes()).isPositive();
    assertThat(metrics.lagSeconds()).isEqualTo(4.0);
  }

  @ParameterizedTest
  @ValueSource(longs = {2L, 5L})
  void shouldSkipPrefixWhenPersistedCursorReachesOrOverlapsTailSegment(final long diskIndex) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(2L);
    final var tail = upload(writer, 5L).position();
    final var segments = segmentKeys(store);
    FileUploadProgress.open(dir)
        .advance(UploadedPosition.of(HISTORY_ID.toString(), diskIndex, diskIndex, true));
    final var progress = FileUploadProgress.open(dir);
    final var recovering = new HookedStore(store);

    // when
    uploader(recovering, journal).progress(progress).build().uploadUpTo(5L);

    // then
    assertThat(recovering.rangeReads).doesNotContain(segments.getFirst());
    assertThat(recovering.awaited)
        .containsExactly(List.of(LOG_ID.historyManifestKey(HISTORY_ID), segments.getLast()));
    assertThat(progress.verified()).contains(tail);
  }

  @Test
  void shouldAwaitOnlyTheBridgeAndTailOnFailover() {
    // given - the previous leader persisted 1, but the store has 1, 2..3 and 4..5
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    final var writer = uploader(store, journal).build();
    FileUploadProgress.open(dir).advance(upload(writer, 1L).position());
    writer.uploadUpTo(3L);
    final var tail = upload(writer, 5L).position();
    final var segments = segmentKeys(store);
    final var progress = FileUploadProgress.open(dir);
    final var recovering = new HookedStore(store);
    recovering.onAwait = keys -> assertThat(progress.verified()).isEmpty();

    // when
    uploader(recovering, journal).progress(progress).build().uploadUpTo(5L);

    // then
    assertThat(recovering.awaited)
        .containsExactly(
            List.of(segments.get(1)),
            List.of(LOG_ID.historyManifestKey(HISTORY_ID), segments.getLast()));
    assertThat(progress.verified()).contains(tail);
  }

  @ParameterizedTest
  @ValueSource(longs = {0L, 1L})
  void shouldNotReleaseMissingEntriesForCompactionAfterInterruptedPrefixReplay(
      final long checkpoint) {
    // given - replay of a missing 1..2 stopped after persisting index 1
    final var store = new HookedStore(new InMemoryObjectStore());
    final var journal = FakeJournal.withApplications(1, 5);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(2L);
    writer.uploadUpTo(5L);
    store.delete(segmentKeys(store).getFirst());
    final var replay =
        uploader(store, journal)
            .progress(FileUploadProgress.open(dir))
            .checkpoint(checkpoint)
            .build();
    final var first = upload(replay, 1L).position();
    final var progress = FileUploadProgress.open(dir);
    assertThat(progress.current()).contains(first);
    final var restarted =
        uploader(store, journal).progress(progress).checkpoint(checkpoint).build();
    store.beforeWrite =
        () -> {
          throw new IllegalStateException("replay unavailable");
        };

    // when / then - the tail at 5 cannot authorize compaction past the hole at 2
    assertThatThrownBy(() -> restarted.uploadUpTo(5L)).hasMessage("replay unavailable");
    assertThat(progress.verified()).isEmpty();
    assertThat(progress.current()).contains(first);

    store.beforeWrite = () -> {};
    restarted.uploadUpTo(5L);
    assertThat(new BackupLogView(store).segmentsCovering(LOG_ID, HISTORY_ID, 1, 5)).isPresent();
    assertThat(progress.verified()).get().extracting(UploadedPosition::index).isEqualTo(5L);
  }

  @ParameterizedTest
  @CsvSource({"0, false", "2, false", "6, true"})
  void shouldReplayMissingPrefixWhenCursorIsMissingNonContiguousOrAhead(
      final long diskIndex, final boolean contiguous) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(2L);
    writer.uploadUpTo(5L);
    store.delete(segmentKeys(store).getFirst());
    if (diskIndex > 0L) {
      FileUploadProgress.open(dir)
          .advance(UploadedPosition.of(HISTORY_ID.toString(), diskIndex, diskIndex, contiguous));
    }
    final var progress = FileUploadProgress.open(dir);

    // when
    uploader(store, journal).progress(progress).build().uploadUpTo(5L);

    // then
    assertThat(new BackupLogView(store).segmentsCovering(LOG_ID, HISTORY_ID, 1, 5)).isPresent();
  }

  @Test
  void shouldRejectLateUploadAfterLeadershipChanged() {
    // given
    final var store = new HookedStore(new InMemoryObjectStore());
    final var progress = newProgress();
    final var uploader =
        uploader(store, FakeJournal.withApplications(1, 5)).progress(progress).build();
    store.afterSegmentWrite = () -> progress.beginTerm(() -> true);

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(5L)).hasMessageContaining("Leadership changed");
    assertThat(progress.verified()).isEmpty();
    final var lower = UploadedPosition.of(HISTORY_ID.toString(), 2L, 2L, true);
    progress.applyReplicated(lower, -1L);
    assertThat(progress.verified()).contains(lower);
  }

  @Test
  void shouldRetryVerificationAfterOutageAndBroadcastEvenWhenCaughtUp() {
    // given - the cursor survived a restart, but the store is initially unavailable
    final var store = new HookedStore(new InMemoryObjectStore());
    final var journal = FakeJournal.withApplications(1, 5);
    final var writer = uploader(store, journal).progress(FileUploadProgress.open(dir)).build();
    writer.uploadUpTo(2L);
    final var uploaded = upload(writer, 5L).position();
    final var progress = FileUploadProgress.open(dir);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var restarted =
        uploader(store, journal).progress(progress).listener(broadcasts::add).build();
    store.listedIndices.clear();
    store.beforeList =
        () -> {
          throw new IllegalStateException("store unavailable");
        };

    // when / then - an outage neither discards nor verifies the cursor
    assertThatThrownBy(() -> restarted.uploadUpTo(5L)).hasMessage("store unavailable");
    assertThat(progress.current()).contains(uploaded);
    assertThat(progress.verified()).isEmpty();
    assertThat(broadcasts).isEmpty();

    // when - the store recovers
    store.beforeList = () -> {};
    assertThat(restarted.uploadUpTo(5L)).isEqualTo(new UploadResult.UpToDate(5L));
    restarted.uploadUpTo(5L);

    // then - one tail lookup, not repeated on the next tick
    assertThat(store.listedIndices).containsExactly(2L, 5L);
    assertThat(store.puts).hasValue(3);
    assertThat(progress.verified()).contains(uploaded);
    assertThat(broadcasts).containsExactly(uploaded);
  }

  @Test
  void shouldUploadFromJournalHeadAfterStoreSwitchEvenIfFirstWriteFails() throws IOException {
    // given - neither the cursor nor the confirmed checkpoint belongs to the empty store
    final var journal = FakeJournal.withApplications(3, 10);
    final var store = new HookedStore(new InMemoryObjectStore());
    FileUploadProgress.open(dir).advance(UploadedPosition.of(HISTORY_ID.toString(), 9L, 9L, true));
    store.beforeWrite =
        () -> {
          throw new IllegalStateException("write failed");
        };
    final var first = uploader(store, journal).progress(FileUploadProgress.open(dir)).build();
    assertThatThrownBy(() -> first.uploadUpTo(10L)).hasMessage("write failed");

    // when - restart again before the first successful upload
    store.beforeWrite = () -> {};
    final var progress = FileUploadProgress.open(dir);
    final var restarted = uploader(store, journal).progress(progress).build();
    final var result = upload(restarted, 7L);

    // then - even an upload below the old index replaces the stale progress
    assertThat(uploadedIndices(store)).containsExactly(3L, 4L, 5L, 6L, 7L);
    assertThat(result.position().contiguous()).isFalse();
    assertThat(progress.verified())
        .contains(UploadedPosition.of(HISTORY_ID.toString(), 7L, 7L, false));
    assertThat(FileUploadProgress.open(dir).current()).isEqualTo(progress.verified());
    // The old store's checkpoint cannot close the gap on the next tick either.
    assertThat(upload(restarted, 10L).position().contiguous()).isFalse();
  }

  @Test
  void shouldResumeFromBehindStoreInsteadOfDiskCursor() throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 8);
    uploader(store, journal).build().uploadUpTo(3L);
    // A gap known only to the previous store must not carry over to this one.
    FileUploadProgress.open(dir).advance(UploadedPosition.of(HISTORY_ID.toString(), 7L, 7L, false));
    final var progress = FileUploadProgress.open(dir);

    // when
    uploader(store, journal).progress(progress).build().uploadUpTo(6L);

    // then
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
    assertThat(progress.verified())
        .contains(UploadedPosition.of(HISTORY_ID.toString(), 6L, 6L, true));
  }

  @Test
  void shouldNotSupersedeRecoveredGapWithCheckpointFromPreviousStore() {
    // given - the configured store has a gap before index 7, the previous store reached 12
    final var store = new InMemoryObjectStore();
    uploadAcrossGapUpTo10(store, newProgress());
    FileUploadProgress.open(dir)
        .advance(UploadedPosition.of(HISTORY_ID.toString(), 12L, 12L, true));
    final var progress = FileUploadProgress.open(dir);
    final var journal = FakeJournal.withApplications(7, 12);
    // Checkpoint 8 is not confirmed by the configured store, so it supplies no baseline.
    final var uploader = uploader(store, journal).progress(progress).build();

    // when - recover the tail without writing another segment
    uploader.uploadUpTo(10L);

    // then - checkpoint 8 cannot close the gap on recovery or on the next tick
    assertThat(progress.verified().orElseThrow().contiguous()).isFalse();
    final var restarted = uploader(store, journal).progress(FileUploadProgress.open(dir)).build();
    assertThat(upload(restarted, 12L).position().contiguous()).isFalse();
  }

  @Test
  void shouldNotBridgeGapInSwitchedStoreWithOldCheckpoint() throws IOException {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 8);
    uploader(store, journal).build().uploadUpTo(3L);
    journal.compactBefore(5L);
    FileUploadProgress.open(dir).advance(UploadedPosition.of(HISTORY_ID.toString(), 7L, 7L, true));
    final var progress = FileUploadProgress.open(dir);

    final var continuous = uploader(store, journal).progress(progress).build();

    // when / then - the retained checkpoint cannot close the gap, even on a cached retry
    assertThat(uploadGap(continuous, 8L).expectedNextIndex()).isEqualTo(4L);
    assertThat(uploadGap(continuous, 8L).expectedNextIndex()).isEqualTo(4L);
    assertThat(progress.verified()).isEmpty();

    // Allowing gaps starts a new range at the head, not at the old store's checkpoint.
    final var resumed = uploader(store, journal).progress(progress).allowGaps().build();
    assertThat(upload(resumed, 7L).position().contiguous()).isFalse();
    assertThat(upload(resumed, 8L).position().contiguous()).isFalse();
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 5L, 6L, 7L, 8L);
  }

  @Test
  void shouldReturnUpToDateWhenTargetIsBelowUploadedIndex() {
    // given
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 5)).build();
    uploader.uploadUpTo(3L);

    // when
    final var result = uploader.uploadUpTo(2L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
  }

  @Test
  void shouldContinueContiguouslyAtExactCompactionBoundary() {
    // given - 1..3 uploaded, then compacted exactly up to the next index to upload
    final var journal = FakeJournal.withApplications(1, 5);
    final var uploader = uploader(new InMemoryObjectStore(), journal).build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(4L);

    // when
    final var result = upload(uploader, 4L);

    // then
    assertThat(result.position().index()).isEqualTo(4L);
    assertThat(result.position().contiguous()).isTrue();
  }

  @Test
  void shouldPreserveChunkProgressAcrossMidCatchupStoreOutage() {
    // given - the third put fails (1 = manifest, 2 = first chunk, 3 = second chunk)
    final var store = new HookedStore(new InMemoryObjectStore());
    final var failOnPut = new AtomicInteger(3);
    store.beforeWrite =
        () -> {
          if (store.puts.get() == failOnPut.get()) {
            throw new IllegalStateException("simulated store outage");
          }
        };
    final var journal = new FakeJournal();
    for (long i = 1; i <= 6; i++) {
      journal.appendApplication(i, i, i * 1_000L, 400);
    }
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(10_000L));
    final var progress = newProgress();
    final var uploader =
        uploader(store, journal)
            .progress(progress)
            .metrics(metrics)
            .options(Options.DEFAULT.withMaxObjectBytes(500).withMaxFrameBytes(500))
            .build();

    // when
    assertThatThrownBy(() -> uploader.uploadUpTo(Long.MAX_VALUE))
        .hasMessageContaining("simulated store outage");

    // then - the first chunk's progress is kept and the remaining lag reported
    assertThat(progress.current().orElseThrow().index()).isGreaterThan(0L).isLessThan(6L);
    assertThat(metrics.lagBytes()).isGreaterThan(0L);
    assertThat(metrics.lagSeconds()).isGreaterThan(0.0);

    // when
    failOnPut.set(Integer.MAX_VALUE);
    final var recovered = upload(uploader, Long.MAX_VALUE);

    // then
    assertThat(recovered.position().index()).isEqualTo(6L);
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
  }

  @Test
  void shouldKeepLogContiguousWhenANewLeaderMissedTheLastProgress() throws IOException {
    // given - the follower last saw progress through 2, but the old leader uploaded through 4
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    final var followerProgress = newProgress();
    final var oldLeader = uploader(store, journal).build();
    followerProgress.applyReplicated(upload(oldLeader, 2L).position(), -1L);
    upload(oldLeader, 4L);

    // when - the follower becomes leader and uploads the rest
    final var newLeader = uploader(store, journal).progress(followerProgress).build();
    upload(newLeader, 5L);
    upload(newLeader, 10L);

    // then - entries 3 and 4 were uploaded twice, and the log is contiguous as it streams
    assertThat(footers(store))
        .extracting(BackupSegmentFooter::indices)
        .containsExactly(
            new IndexRange(1, 2),
            new IndexRange(3, 4),
            new IndexRange(3, 5),
            new IndexRange(6, 10));
    final var view = new io.camunda.zeebe.backup.log.BackupLogView(store);
    assertThat(view.hasContiguousCoverageBackTo(LOG_ID, HISTORY_ID, 1, 10, 2)).isTrue();
    assertThat(view.contiguousPositionFrom(LOG_ID, HISTORY_ID, 1, 2, 10)).hasValue(10L);
    final var streamed = new ArrayList<DirectBuffer>();
    view.streamIndexRange(
        LOG_ID,
        HISTORY_ID,
        1,
        10,
        entry -> streamed.add(BufferUtil.cloneBuffer(entry.copy().serializedRecord())));
    assertThat(streamed)
        .containsExactlyElementsOf(
            LongStream.rangeClosed(1, 10).mapToObj(journal::serializedRecord).toList());
  }

  @Test
  void shouldAwaitSegmentAndManifestReplicationBeforeAdvancingProgress() {
    // given
    final var store = new HookedStore(new InMemoryObjectStore());
    final var journal = FakeJournal.withApplications(1, 1);
    final var progress = newProgress();
    final var progressWhileAwaiting = new ArrayList<Optional<UploadedPosition>>();
    store.onAwait = keys -> progressWhileAwaiting.add(progress.current());
    final var uploader = uploader(store, journal).progress(progress).build();

    // when
    uploader.uploadUpTo(1L);
    journal.appendApplications(2, 2);
    uploader.uploadUpTo(2L);

    // then - the manifest is awaited with the first segment only, each before progress covers it
    final var segmentKeys = segmentKeys(store);
    assertThat(store.awaited)
        .containsExactly(
            List.of(LOG_ID.historyManifestKey(HISTORY_ID), segmentKeys.get(0)),
            List.of(segmentKeys.get(1)));
    assertThat(progressWhileAwaiting.get(0)).isEmpty();
    assertThat(progressWhileAwaiting.get(1))
        .get()
        .extracting(UploadedPosition::index)
        .isEqualTo(1L);
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(2L);
  }

  @Test
  void shouldNotAdvanceProgressWhenReplicationAwaitFails() {
    // given
    final var store = new HookedStore(new InMemoryObjectStore());
    final var replicationFails = new AtomicBoolean(true);
    store.onAwait =
        keys -> {
          if (replicationFails.get()) {
            throw new IllegalStateException("simulated replication timeout");
          }
        };
    final var progress = newProgress();
    final var uploader =
        uploader(store, FakeJournal.withApplications(1, 1)).progress(progress).build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(1L)).hasMessage("simulated replication timeout");
    assertThat(progress.current()).isEmpty();

    // when
    replicationFails.set(false);
    final var result = uploader.uploadUpTo(1L);

    // then - the segment is recovered from the store, awaiting the manifest again as its
    // replication was never confirmed
    assertThat(result).isEqualTo(new UploadResult.UpToDate(1L));
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(1L);
    assertThat(store.awaited)
        .hasSize(2)
        .allSatisfy(keys -> assertThat(keys).startsWith(LOG_ID.historyManifestKey(HISTORY_ID)));
  }

  @Test
  void shouldNotBroadcastIgnoredProgressAndReportPersistedProgress() {
    // given - progress at 1 that ignores every further advance
    final var fileProgress = newProgress();
    fileProgress.advance(UploadedPosition.of(HISTORY_ID.toString(), 1L, 10L, true));
    final var ignoringProgress =
        new ForwardingUploadProgress(fileProgress) {
          @Override
          public boolean advanceIfClearedAt(
              final UploadedPosition progress,
              final long expectedClearedAtPosition,
              final long generation) {
            return false;
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 3))
            .progress(ignoringProgress)
            .listener(broadcasts::add)
            .build();

    // when
    final var result = upload(uploader, 3L);

    // then
    assertThat(broadcasts).isEmpty();
    assertThat(result.position()).isEqualTo(fileProgress.current().orElseThrow());
    assertThat(result.position().index()).isOne();
  }

  @Test
  void shouldNotRecordUploadedObjectWhenProgressIsClearedDuringUpload() {
    // given - a clear runs while the first segment is written
    final var progress = newProgress();
    final var store = new HookedStore(new InMemoryObjectStore());
    store.afterSegmentWrite = () -> progress.clearAt(500L);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, FakeJournal.withApplications(1, 3))
            .progress(progress)
            .listener(broadcasts::add)
            .build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastUploadedProgressClearedRightAfterRecordingIt() {
    // given - a clear runs right after the first uploaded object is recorded
    final var fileProgress = newProgress();
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 3))
            .progress(interferingAfterFirstAdvance(fileProgress, () -> fileProgress.clearAt(500L)))
            .listener(broadcasts::add)
            .build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastUploadedProgressReplacedByOtherHistoryRightAfterRecordingIt() {
    // given - progress of another history replaces the first uploaded object right after it is
    // recorded
    final var fileProgress = newProgress();
    final var otherHistory = UploadedPosition.of(UUID.randomUUID().toString(), 7L, 70L, true);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 3))
            .progress(
                interferingAfterFirstAdvance(fileProgress, () -> fileProgress.reset(otherHistory)))
            .listener(broadcasts::add)
            .build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("no longer holds");
    assertThat(fileProgress.current()).contains(otherHistory);
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldReportPersistedPositionWhenRecordlessObjectFollowsAllowedGap() {
    // given - 1..3 uploaded, then a gap before the recordless entries 7 and 8
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 3);
    for (long i = 4; i <= 8; i++) {
      journal.appendInitial(i);
    }
    final var progress = newProgress();
    uploader(store, journal).progress(progress).build().uploadUpTo(3L);
    journal.compactBefore(7L);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, journal).progress(progress).listener(broadcasts::add).allowGaps().build();

    // when
    final var result = upload(uploader, 8L);

    // then - the recordless object keeps the previously uploaded position 3
    final var persisted = progress.current().orElseThrow();
    assertThat(persisted.index()).isEqualTo(8L);
    assertThat(persisted.position()).hasValue(3L);
    assertThat(result.position()).isEqualTo(persisted);
    assertThat(broadcasts).containsExactly(persisted);
  }

  @Test
  void shouldRecoverFromObjectStoreOnLeaderFailoverAfterSnapshotTransfer() throws IOException {
    // given - leader 1 uploads 1..5 and recordless 6; the journal is compacted up to 7; leader 2
    // has stale local progress at 2 after a snapshot transfer
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    journal.appendInitial(6);
    final var leader1 = uploader(store, journal).build();
    leader1.uploadUpTo(5L);
    leader1.uploadUpTo(6L);
    journal.appendApplications(7, 7);
    journal.compactBefore(7L);
    FileUploadProgress.open(dir).advance(UploadedPosition.of(HISTORY_ID.toString(), 2L, 2L, true));
    final var leader2Progress = FileUploadProgress.open(dir);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var leader2 =
        uploader(store, journal).progress(leader2Progress).listener(broadcasts::add).build();

    // when
    final var result = upload(leader2, Long.MAX_VALUE);

    // then - the cursor proves position 2, not the unverified 3..5 before the recordless tail
    assertThat(result.position())
        .isEqualTo(UploadedPosition.of(HISTORY_ID.toString(), 7L, 7L, true));
    assertThat(leader2Progress.current()).contains(result.position());
    assertThat(broadcasts)
        .containsExactly(
            UploadedPosition.of(HISTORY_ID.toString(), 6L, 2L, true), result.position());
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L);
  }

  @Test
  void shouldNotTreatAProvenLowerPositionAsTheLastRecordOnTheNextFailover() {
    // given - the previous leader had compacted through 7 and could only prove position 2
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    journal.appendInitial(6);
    journal.appendInitial(7);
    uploader(store, journal).build().uploadUpTo(7L);
    final var saved = UploadedPosition.of(HISTORY_ID.toString(), 7, 2, true);
    FileUploadProgress.open(dir).advance(saved);
    final var progress = FileUploadProgress.open(dir);

    // when - the next leader still retains records 3..5 before the recordless tail
    final var result = uploader(store, journal).progress(progress).build().uploadUpTo(7L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(7L));
    assertThat(progress.verified()).contains(saved);
  }

  @Test
  void shouldRejectAJournalBehindTheProvenPositionBeforeARecordlessTail() {
    // given - the stored log reaches position 5 before the recordless tail
    final var store = new InMemoryObjectStore();
    final var original = FakeJournal.withApplications(1, 5);
    original.appendInitial(6);
    FileUploadProgress.open(dir).advance(upload(uploader(store, original).build(), 6L).position());
    final var progress = FileUploadProgress.open(dir);
    final var restored = FakeJournal.withApplications(1, 4);
    restored.appendInitial(5);
    restored.appendInitial(6);

    // when / then - the restored journal also ends at index 6, but only reaches position 4
    assertThatThrownBy(() -> uploader(store, restored).progress(progress).build().uploadUpTo(6L))
        .hasMessageContaining("holds other records");
    assertThat(progress.verified()).isEmpty();
  }

  @Test
  void shouldListOnlySegmentsFromJournalHeadWhenRecoveringFromStore() {
    // given - 1..10 uploaded as one segment each, then the journal is compacted up to 8
    final var inMemory = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    final var writer = uploader(inMemory, journal).build();
    for (long i = 1; i <= 10; i++) {
      journal.appendApplications(i, i);
      writer.uploadUpTo(i);
    }
    journal.appendInitial(11L);
    writer.uploadUpTo(11L);
    journal.compactBefore(8L);
    final var store = new HookedStore(inMemory);
    final var progress = newProgress();
    progress.advance(UploadedPosition.of(HISTORY_ID.toString(), 11L, 10L, true));
    progress.beginTerm(() -> true);

    // when
    final var result = uploader(store, journal).progress(progress).build().uploadUpTo(11L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(11L));
    assertThat(progress.current().orElseThrow().position()).hasValue(10L);
    assertThat(store.listStartAfters).isNotEmpty().doesNotContainNull();
    assertThat(store.listedIndices).isNotEmpty().allSatisfy(i -> assertThat(i).isGreaterThan(6L));
    assertThat(store.listedIndices).contains(7L);
  }

  @Test
  void shouldBoundRecoveryReplicationBatches() {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 130);
    final var writer = uploader(store, journal).build();
    for (int i = 1; i <= 130; i++) {
      writer.uploadUpTo(i);
    }
    final var recovering = new HookedStore(store);

    // when
    uploader(recovering, journal).build().uploadUpTo(130L);

    // then
    assertThat(recovering.awaited)
        .allSatisfy(batch -> assertThat(batch).hasSizeLessThanOrEqualTo(128));
    assertThat(recovering.awaited).flatExtracting(batch -> batch).containsAll(segmentKeys(store));
  }

  @Test
  void shouldAwaitRecoveredPrefixTailAndManifestReplicationBeforeRecordingProgress() {
    // given - a previous leader uploaded each entry in a separate segment
    final var inMemory = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 3);
    final var writer = uploader(inMemory, journal).build();
    writer.uploadUpTo(1L);
    writer.uploadUpTo(2L);
    writer.uploadUpTo(3L);
    final var segments = segmentKeys(inMemory);
    final var store = new HookedStore(inMemory);
    final var progress = newProgress();
    final var progressWhileAwaiting = new ArrayList<Optional<UploadedPosition>>();
    store.onAwait = keys -> progressWhileAwaiting.add(progress.current());

    // when
    final var result = uploader(store, journal).progress(progress).build().uploadUpTo(3L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
    assertThat(store.awaited)
        .containsExactly(
            List.of(segments.get(0), segments.get(1)),
            List.of(LOG_ID.historyManifestKey(HISTORY_ID), segments.get(2)));
    assertThat(progressWhileAwaiting).containsExactly(Optional.empty(), Optional.empty());
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(3L);
  }

  @Test
  void shouldNotRecordRecoveredStoreTailWhenProgressIsClearedDuringRecovery() {
    // given - 1..3 uploaded; a new leader's progress is cleared while it lists the store tail
    final var inMemory = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 3);
    uploader(inMemory, journal).build().uploadUpTo(3L);
    final var progress = newProgress();
    final var store = new HookedStore(inMemory);
    store.beforeList = () -> progress.clearAt(500L);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, journal).progress(progress).listener(broadcasts::add).build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(progress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldNotBroadcastRecoveredStoreTailClearedRightAfterRecordingIt() {
    // given - 1..3 uploaded; a new leader's progress is cleared right after it records the
    // recovered store tail
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 3);
    uploader(store, journal).build().uploadUpTo(3L);
    final var fileProgress = newProgress();
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, journal)
            .progress(interferingAfterFirstAdvance(fileProgress, () -> fileProgress.clearAt(500L)))
            .listener(broadcasts::add)
            .build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cleared at position 500");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
  }

  @Test
  void shouldResolveStartAgainWhenRecoveredStoreTailIsIgnoredByProgress() {
    // given - 1..3 uploaded; a new leader's progress ignores its first update without a clear
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 3);
    uploader(store, journal).build().uploadUpTo(3L);
    final var fileProgress = newProgress();
    final var ignoreNextAdvance = new AtomicBoolean(true);
    final var ignoringOnce =
        new ForwardingUploadProgress(fileProgress) {
          @Override
          public boolean advanceIfClearedAt(
              final UploadedPosition progress,
              final long expectedClearedAtPosition,
              final long generation) {
            return !ignoreNextAdvance.getAndSet(false)
                && super.advanceIfClearedAt(progress, expectedClearedAtPosition, generation);
          }
        };
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, journal).progress(ignoringOnce).listener(broadcasts::add).build();

    // when / then - the ignored recovery is neither broadcast nor resumed from
    assertThatThrownBy(() -> uploader.uploadUpTo(3L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("recovered from the object store");
    assertThat(fileProgress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();

    // when
    final var result = uploader.uploadUpTo(3L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(3L));
    assertThat(broadcasts).containsExactly(fileProgress.current().orElseThrow());
    assertThat(broadcasts.getFirst().index()).isEqualTo(3L);
  }

  @Test
  void shouldBroadcastPersistedProgressWhenRecoveringRecordlessStoreTail() {
    // given - only recordless entries 1..4 are uploaded; a new leader's progress at 2 still covers
    // position 20 and lags behind the journal head 5
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    for (long i = 1; i <= 4; i++) {
      journal.appendInitial(i);
    }
    uploader(store, journal).build().uploadUpTo(4L);
    journal.appendApplications(5, 5);
    journal.compactBefore(5L);
    final var progress = newProgress();
    progress.advance(UploadedPosition.of(HISTORY_ID.toString(), 2L, 20L, true));
    final var broadcasts = new ArrayList<UploadedPosition>();

    // when
    final var result =
        uploader(store, journal)
            .progress(progress)
            .listener(broadcasts::add)
            .build()
            .uploadUpTo(4L);

    // then - the recovered tail keeps the stored position, and that is what is broadcast
    final var persisted = UploadedPosition.of(HISTORY_ID.toString(), 4L, 20L, true);
    assertThat(result).isEqualTo(new UploadResult.UpToDate(4L));
    assertThat(progress.current()).contains(persisted);
    assertThat(broadcasts).containsExactly(persisted);
  }

  @Test
  void shouldRefuseStoreTailPastCommittedJournalAfterInPlaceRestore() {
    // given - 1..10 uploaded; the partition is restored in place to index 5 of the same history,
    // which drops its local progress
    final var store = new InMemoryObjectStore();
    uploader(store, FakeJournal.withApplications(1, 10)).build().uploadUpTo(10L);
    final var storedSegments = segmentKeys(store);
    final var restored = FakeJournal.withApplications(1, 5);
    final var progress = newProgress();
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var uploader =
        uploader(store, restored).progress(progress).listener(broadcasts::add).build();

    // when / then - the stored 6..10 are not adopted as the restored log's progress
    assertThatThrownBy(() -> uploader.uploadUpTo(5L))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("store tail at index 10")
        .hasMessageContaining("committed journal ends at index 5")
        .hasMessageContaining("in-place restore");
    assertThat(progress.current()).isEmpty();
    assertThat(broadcasts).isEmpty();
    assertThat(segmentKeys(store)).isEqualTo(storedSegments);
  }

  @ParameterizedTest(name = "restored log continues with applications at indices {0}..{1}")
  @CsvSource({
    // the restored log reaches position 9 only at index 11
    "8, 11",
    // the restored log ends at position 8 at index 10
    "8, 10",
    // the restored log reaches position 10 at index 10
    "6, 11"
  })
  void shouldRefuseStoreTailWhoseRecordsDifferFromCommittedJournal(
      final long firstApplicationIndex, final long lastIndex) {
    // given - 1..9 and recordless 10 uploaded; the partition is restored in place to index 5
    // and its new log reaches index 10 with other records
    final var store = new InMemoryObjectStore();
    final var original = FakeJournal.withApplications(1, 9);
    original.appendInitial(10);
    uploader(store, original).build().uploadUpTo(10L);
    final var storedSegments = segmentKeys(store);
    final var restored = FakeJournal.withApplications(1, 5);
    for (long i = 6; i < firstApplicationIndex; i++) {
      restored.appendInitial(i);
    }
    for (long i = firstApplicationIndex; i <= lastIndex; i++) {
      restored.appendApplication(i, 6 + (i - firstApplicationIndex), i * 1_000L);
    }
    final var progress = newProgress();
    final var uploader = uploader(store, restored).progress(progress).build();

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(lastIndex))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("store tail at index 10 (position 9)")
        .hasMessageContaining("holds other records");
    assertThat(progress.current()).isEmpty();
    assertThat(segmentKeys(store)).isEqualTo(storedSegments);
  }

  @ParameterizedTest
  @CsvSource({"1, 0, false", "6, 0, false", "8, 0, false", "8, 5, false", "8, 8, true"})
  void shouldOnlyBroadcastPositionsProvenDuringRecordlessTailRecovery(
      final long journalFirstIndex, final long diskIndex, final boolean contiguous)
      throws IOException {
    // given - 1..5 and recordless 6..7 uploaded; no usable cursor
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    journal.appendInitial(6);
    journal.appendInitial(7);
    uploader(store, journal).build().uploadUpTo(7L);
    final var segments = segmentKeys(store);
    journal.appendApplication(8, 6, 8_000L);
    journal.compactBefore(journalFirstIndex);
    if (diskIndex > 0L) {
      FileUploadProgress.open(dir)
          .advance(UploadedPosition.of(HISTORY_ID.toString(), diskIndex, 5L, contiguous));
    }
    final var progress = FileUploadProgress.open(dir);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var recovering = new HookedStore(store);
    final var leader =
        uploader(recovering, journal).progress(progress).listener(broadcasts::add).build();

    // when
    leader.uploadUpTo(7L);

    // then - only a retained bridge proves position 5
    final var recovered = progress.verified().orElseThrow();
    assertThat(recovered.index()).isEqualTo(7L);
    assertThat(broadcasts).containsExactly(recovered);
    if (journalFirstIndex == 1L) {
      assertThat(recovering.awaited).flatExtracting(batch -> batch).containsAll(segments);
      assertThat(recovered.position()).hasValue(5L);
    } else {
      assertThat(recovered.position()).isEmpty();
      assertThat(recovering.rangeReads).doesNotContain(segments.getFirst());
      assertThat(recovering.awaited)
          .containsExactly(List.of(LOG_ID.historyManifestKey(HISTORY_ID), segments.getLast()));
    }

    // when - the next application supplies a new compaction position
    final var result = upload(leader, 8L);

    // then
    assertThat(result.position().index()).isEqualTo(8L);
    assertThat(result.position().position()).hasValue(6L);
    assertThat(broadcasts).containsExactly(recovered, result.position());
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L);
  }

  @Test
  void shouldNotBroadcastBridgePositionUntilReplicationSucceeds() {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    journal.appendInitial(6);
    journal.appendInitial(7);
    uploader(store, journal).build().uploadUpTo(7L);
    final var bridge = segmentKeys(store).getFirst();
    final var recovering = new HookedStore(store);
    final var broadcasts = new ArrayList<UploadedPosition>();
    final var progress = newProgress();
    final var leader =
        uploader(recovering, journal).progress(progress).listener(broadcasts::add).build();
    recovering.onAwait =
        keys -> {
          if (keys.contains(bridge)) {
            throw new IllegalStateException("bridge replication failed");
          }
        };

    // when / then
    assertThatThrownBy(() -> leader.uploadUpTo(7L)).hasMessage("bridge replication failed");
    assertThat(progress.verified()).isEmpty();
    assertThat(broadcasts).isEmpty();

    // when / then - a retry proves the position even without a new upload
    recovering.onAwait = keys -> {};
    leader.uploadUpTo(7L);
    assertThat(broadcasts).containsExactly(UploadedPosition.of(HISTORY_ID.toString(), 7, 5, true));
  }

  @Test
  void shouldRejectApplicationsInPlaceOfARecordlessTailAfterCompaction() {
    // given
    final var store = new InMemoryObjectStore();
    final var original = FakeJournal.withApplications(1, 5);
    original.appendInitial(6);
    original.appendInitial(7);
    uploader(store, original).build().uploadUpTo(7L);
    final var restored = FakeJournal.withApplications(6, 7);
    final var progress = newProgress();

    // when / then
    assertThatThrownBy(() -> uploader(store, restored).progress(progress).build().uploadUpTo(7L))
        .hasMessageContaining("holds other records");
    assertThat(progress.verified()).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void shouldRetryIncompleteTailReadInsteadOfStartingFromScratch(final boolean missing) {
    // given
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    uploader(store, journal).build().uploadUpTo(5L);
    final var tail = segmentKeys(store).getLast();
    final var unavailable =
        new ForwardingObjectStore(store) {
          @Override
          public Optional<byte[]> getRange(final String key, final long offset, final int length) {
            if (key.equals(tail)) {
              return missing ? Optional.empty() : Optional.of(new byte[length - 1]);
            }
            return super.getRange(key, offset, length);
          }
        };
    final var progress = newProgress();

    // when / then
    assertThatThrownBy(
            () -> uploader(unavailable, journal).progress(progress).build().uploadUpTo(5L))
        .hasMessageContaining(tail);
    assertThat(progress.verified()).isEmpty();
    assertThat(segmentKeys(store)).containsExactly(tail);
  }

  @Test
  void shouldIgnoreCorruptOrMismatchedTailSegmentDuringStoreRecovery() throws IOException {
    // given - valid 1..3, a segment with a mismatched footer at 5 and a truncated one at 6
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 6);
    uploader(store, journal).build().uploadUpTo(3L);
    final byte[] validSegment = store.get(segmentKeys(store).getFirst()).orElseThrow();
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, 5L).key(), validSegment);
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, 6L).key(), new byte[] {1, 2, 3, 4});

    // when
    final var result = upload(uploader(store, journal).build(), 6L);

    // then - resumed from 4, ignoring the invalid tails
    assertThat(result.position().index()).isEqualTo(6L);
    final var segmentsEndingAt6 =
        store.list(LOG_ID.segmentsPrefix(HISTORY_ID), null, 100).stream()
            .filter(o -> BackupSegmentKey.parse(o.key()).lastIndex() == 6L && o.size() > 10)
            .toList();
    assertThat(segmentsEndingAt6).hasSize(1);
    final var footer =
        BackupSegmentFooter.decode(store.get(segmentsEndingAt6.getFirst().key()).orElseThrow());
    assertThat(footer.indices().first()).isEqualTo(4L);
  }

  @Test
  void shouldKeepTheVerifiedBridgePositionAcrossManyRecordlessSegments() {
    // given - one application segment followed by 20 recordless segments
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 777L, 1_000L);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(1L);
    for (long i = 2; i <= 21; i++) {
      journal.appendInitial(i);
      writer.uploadUpTo(i);
    }
    final var progress = newProgress();

    // when
    final var result = uploader(store, journal).progress(progress).build().uploadUpTo(21L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(21L));
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(21L);
    assertThat(progress.current().orElseThrow().position()).hasValue(777L);
  }

  @Test
  void shouldIgnoreCorruptOrForeignSegmentsWhenVerifyingTheBridge() {
    // given - App(1) at position 777 and recordless segments 2..4, plus segments with a later
    // position 999 that must not be trusted: one of partition 2 and one with corrupt metadata
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 777L, 1_000L);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(1L);
    for (long i = 2; i <= 4; i++) {
      journal.appendInitial(i);
      writer.uploadUpTo(i);
    }
    store.put(
        BackupSegmentKey.random(LOG_ID, HISTORY_ID, 3L).key(),
        singleSegment(PARTITION_ID + 1, 3L, 999L));
    final byte[] corruptSegment = singleSegment(PARTITION_ID, 2L, 999L);
    final int lastMetadataByte = corruptSegment.length - BackupSegmentFooter.LENGTH - 1;
    corruptSegment[lastMetadataByte] = (byte) ~corruptSegment[lastMetadataByte];
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, 2L).key(), corruptSegment);
    final var progress = newProgress();

    // when
    final var result = uploader(store, journal).progress(progress).build().uploadUpTo(4L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(4L));
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(4L);
    assertThat(progress.current().orElseThrow().position()).hasValue(777L);
  }

  @Test
  void shouldRecoverTailAndPositionAcrossMultipleListPages() {
    // given - one application segment, 10 recordless segments and a corrupt tail span 4 pages
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(1, 555L, 1_000L);
    final var writer = uploader(store, journal).build();
    writer.uploadUpTo(1L);
    for (long i = 2; i <= 11; i++) {
      journal.appendInitial(i);
      writer.uploadUpTo(i);
    }
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, 99L).key(), new byte[] {9, 9, 9});
    final var progress = newProgress();

    // when
    final var result =
        uploader(store, journal).progress(progress).listPageSize(3).build().uploadUpTo(11L);

    // then
    assertThat(result).isEqualTo(new UploadResult.UpToDate(11L));
    assertThat(progress.current()).get().extracting(UploadedPosition::index).isEqualTo(11L);
    assertThat(progress.current().orElseThrow().position()).hasValue(555L);
  }

  @Test
  void shouldResetUploadProgressWhenSwitchingToNewHistory() {
    // given
    final var currentHistory = new AtomicReference<>(randomHistory());
    final var progress = newProgress();
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 5))
            .progress(progress)
            .history(() -> Optional.of(currentHistory.get()))
            .build();
    uploader.uploadUpTo(3L);
    final var history2 = randomHistory();
    currentHistory.set(history2);

    // when
    final var switched = upload(uploader, 5L);

    // then
    assertThat(switched.position().historyId()).isEqualTo(history2.historyId().toString());
    assertThat(progress.current()).contains(switched.position());
  }

  @Test
  void shouldDropOtherHistoryProgressOnSwitchWithNothingToUpload() {
    // given - 1..5 uploaded in history 1; history 2 starts uploading after the journal's end
    final var currentHistory = new AtomicReference<>(randomHistory());
    final var initialStart = new AtomicReference<>(InitialUploadStart.FROM_HEAD);
    final var progress = newProgress();
    progress.clearAt(500L);
    final var uploader =
        uploader(new InMemoryObjectStore(), FakeJournal.withApplications(1, 5))
            .progress(progress)
            .history(() -> Optional.of(currentHistory.get()))
            .initialStart(initialStart::get)
            .build();
    uploader.uploadUpTo(5L);
    currentHistory.set(randomHistory());
    initialStart.set(new InitialUploadStart(6L, 0L));

    // when
    final var result = uploader.uploadUpTo(5L);

    // then - history 1's progress no longer caps compaction
    assertThat(result).isInstanceOf(UploadResult.UpToDate.class);
    assertThat(progress.current()).isEmpty();
    assertThat(progress.clearedAtPosition()).isEqualTo(500L);
  }

  @Test
  void shouldDropOtherHistoryProgressOnSwitchBeforeStoreLookupFails() {
    // given - 1..3 uploaded in history 1, then the store becomes unreachable
    final var store = new HookedStore(new InMemoryObjectStore());
    final var currentHistory = new AtomicReference<>(randomHistory());
    final var progress = newProgress();
    final var uploader =
        uploader(store, FakeJournal.withApplications(1, 3))
            .progress(progress)
            .history(() -> Optional.of(currentHistory.get()))
            .build();
    uploader.uploadUpTo(3L);
    currentHistory.set(randomHistory());
    store.beforeList =
        () -> {
          throw new IllegalStateException("simulated store outage");
        };

    // when / then
    assertThatThrownBy(() -> uploader.uploadUpTo(3L)).hasMessage("simulated store outage");
    assertThat(progress.current()).isEmpty();
  }

  @ParameterizedTest(name = "journal from {0}, target {1}")
  @CsvSource({
    // the target lies past the journal head
    "7, 10",
    // the target lies before the journal head, so nothing is left to upload up to it
    "7, 6",
    // compaction removed every entry, e.g. after a snapshot
    "11, 9223372036854775807"
  })
  void shouldFailWithUploadGapExceptionWhenGapDetectedInContinuousMode(
      final long journalFirstIndex, final long targetIndex) {
    // given - 1..3 uploaded, then the entries from 4 on compacted away
    final var journal = FakeJournal.withApplications(1, 10);
    final var uploader = uploader(new InMemoryObjectStore(), journal).build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(journalFirstIndex);

    // when
    final var gap = uploadGap(uploader, targetIndex);

    // then
    assertThat(gap.expectedNextIndex()).isEqualTo(4L);
    assertThat(gap.journalFirstIndex()).isEqualTo(journalFirstIndex);
    assertThat(gap.storeLastIndex()).hasValue(3L);
    assertThat(gap)
        .hasMessageContaining("compaction is held")
        .hasMessageContaining("disk usage will grow")
        .hasMessageContaining("unset log-upload-interval")
        .hasMessageContaining("switch the backup store base path");
  }

  @Test
  void shouldLookUpStoreTailAfterSwitchingHistoriesWithACachedGap() {
    // given - the first history has a gap between its store tail and the journal head
    final var store = new HookedStore(new InMemoryObjectStore());
    final var journal = FakeJournal.withApplications(1, 10);
    final var currentHistory = new AtomicReference<>(randomHistory());
    final var uploader =
        uploader(store, journal).history(() -> Optional.of(currentHistory.get())).build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);
    assertThat(uploadGap(uploader, 10L).storeLastIndex()).hasValue(3L);
    final int listsBeforeSwitch = store.lists.get();

    // when
    final var newHistory = randomHistory();
    currentHistory.set(newHistory);
    final var uploaded = upload(uploader, 10L);

    // then - the new history can upload instead of inheriting the gap
    assertThat(store.lists.get()).isGreaterThan(listsBeforeSwitch);
    assertThat(uploaded.position().historyId()).isEqualTo(newHistory.historyId().toString());
  }

  @Test
  void shouldNotListStoreAgainWhileGapPersistsInContinuousMode() {
    // given - 1..3 uploaded as one segment each, then 4..6 compacted away
    final var inMemory = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    final var progress = newProgress();
    final var writer = uploader(inMemory, journal).progress(progress).build();
    for (long i = 1; i <= 3; i++) {
      writer.uploadUpTo(i);
    }
    journal.compactBefore(7L);
    final var store = new HookedStore(inMemory);
    final var checkpoint = new AtomicLong(0L);
    final var uploader =
        uploader(store, journal)
            .progress(progress)
            .initialStart(() -> InitialUploadStart.of(checkpoint.get()))
            .build();
    uploadGap(uploader, 10L);
    final int listsOfFirstRun = store.lists.get();

    // when
    final var gap = uploadGap(uploader, 10L);

    // then - the cached stale tail still reports the gap against the store tail
    assertThat(listsOfFirstRun).isPositive();
    assertThat(store.lists).hasValue(listsOfFirstRun);
    assertThat(gap.storeLastIndex()).hasValue(3L);

    // when - a confirmed checkpoint retained in the journal supersedes the gap
    checkpoint.set(8L);
    final var resumed = upload(uploader, 10L);

    // then
    assertThat(resumed.position().index()).isEqualTo(10L);
    assertThat(resumed.position().contiguous()).isTrue();
    assertThat(store.lists).hasValue(listsOfFirstRun);
  }

  @Test
  void shouldResumeWithoutGapInContinuousModeWhenRetainedCheckpointSupersedesLaggingProgress()
      throws IOException {
    // given - 1..3 uploaded; local progress at 3 lags behind compaction up to 7, but the journal
    // still holds the confirmed checkpoint entry at 8
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    final var progress = newProgress();
    uploader(store, journal).progress(progress).build().uploadUpTo(3L);
    journal.compactBefore(7L);
    final var uploader = uploader(store, journal).progress(progress).checkpoint(8L).build();

    // when
    final var result = upload(uploader, 10L);

    // then - only the log after the confirmed backup must be gap-free
    assertThat(result.position().index()).isEqualTo(10L);
    assertThat(result.position().contiguous()).isTrue();
    assertThat(uploadedIndices(store)).containsExactly(1L, 2L, 3L, 8L, 9L, 10L);
  }

  @Test
  void shouldMarkNonContiguousWhenGapDetectedAndGapsAllowed() {
    // given - 1..3 uploaded, then 4..6 compacted away
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    final var progress = newProgress();
    uploader(store, journal).progress(progress).build().uploadUpTo(3L);
    journal.compactBefore(7L);

    // when
    final var result = upload(uploader(store, journal).progress(progress).allowGaps().build(), 10L);

    // then
    assertThat(result.position().index()).isEqualTo(10L);
    assertThat(result.position().contiguous()).isFalse();
  }

  @Test
  void shouldStartNewRangeAtJournalHeadWhenConfirmedCheckpointWasCompactedOnEmptyStore()
      throws IOException {
    // given - neither progress nor the store hold uploads, and compaction removed the confirmed
    // checkpoint at 3 and the log after it, e.g. on a partition restored into a new store path;
    // the start resolved for it either still points at the checkpoint or at the journal head
    for (final var initialStart :
        List.of(InitialUploadStart.of(3L), new InitialUploadStart(7L, 6L))) {
      for (final boolean allowGaps : List.of(false, true)) {
        final var store = new InMemoryObjectStore();
        final var journal = FakeJournal.withApplications(1, 12);
        journal.compactBefore(7L);
        final var progress = newProgress();
        final var uploader =
            uploader(store, journal)
                .progress(progress)
                .initialStart(initialStart)
                .options(Options.DEFAULT.withAllowGaps(allowGaps))
                .build();

        // when
        final var result = upload(uploader, 10L);

        // then - uploads start at the head without claiming continuity with the compacted backup
        assertThat(result.position().index()).isEqualTo(10L);
        assertThat(result.position().contiguous()).isFalse();
        assertThat(progress.current().orElseThrow().contiguous()).isFalse();
        assertThat(uploadedIndices(store)).first().isEqualTo(7L);

        // when - a newer confirmed checkpoint after the head supersedes the compacted log
        final var superseded =
            upload(uploader(store, journal).progress(progress).checkpoint(10L).build(), 12L);

        // then
        assertThat(superseded.position().contiguous()).isTrue();
      }
    }
  }

  @Test
  void shouldFailWhenConfirmedCheckpointWasCompactedAndStoreHoldsHistoryInContinuousMode() {
    // given - the store holds 1..3 of this history, and compaction removed the confirmed
    // checkpoint at 5 and the log after it
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    uploader(store, journal).build().uploadUpTo(3L);
    journal.compactBefore(7L);
    final var uploader =
        uploader(store, journal).initialStart(new InitialUploadStart(7L, 6L)).build();

    // when
    final var gap = uploadGap(uploader, 10L);

    // then
    assertThat(gap.expectedNextIndex()).isEqualTo(4L);
    assertThat(gap.journalFirstIndex()).isEqualTo(7L);
    assertThat(gap.storeLastIndex()).hasValue(3L);
  }

  @Test
  void shouldStartAtJournalHeadWithoutGapWhenOnlyEntriesBeforeRetainedCheckpointWereCompacted() {
    // given - uploads should start at 51, but compaction removed 51..59; the journal still holds
    // the confirmed checkpoint entry at 120
    final var journal = FakeJournal.withApplications(51, 125);
    journal.compactBefore(60L);
    final var uploader =
        uploader(new InMemoryObjectStore(), journal)
            .initialStart(new InitialUploadStart(51L, 120L))
            .build();

    // when
    final var result = upload(uploader, 125L);

    // then - the compacted entries precede the checkpoint, so they are no gap
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
  }

  @Test
  void shouldResumeContiguouslyFromNewerConfirmedCheckpointWhenReEnabledOverStaleStoreTail() {
    // given - 1..3 uploaded, uploads disabled (clearing local progress), then the journal moved on
    // and was compacted up to the confirmed checkpoint at 100
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 5);
    final var progress = newProgress();
    uploader(store, journal).progress(progress).build().uploadUpTo(3L);
    progress.clearAt(1L);
    journal.appendApplications(100, 102);
    journal.compactBefore(100L);
    final var reEnabled = uploader(store, journal).progress(progress).checkpoint(100L).build();

    // when - re-enabled over the stale tail, then local progress is cleared again
    final var uploaded = upload(reEnabled, 102L);
    progress.clearAt(2L);
    journal.appendApplications(103, 103);
    final var next = upload(reEnabled, 103L);

    // then - the gap after 3 lies before the checkpoint, so uploads stay contiguous
    assertThat(uploaded.position().index()).isEqualTo(102L);
    assertThat(uploaded.position().contiguous()).isTrue();
    assertThat(next.position().contiguous()).isTrue();
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastNextIndexDuringUpload() {
    // given - the journal is compacted up to 6 while the first segment is written
    final var journal = FakeJournal.withApplications(1, 10, 200);
    final var progress = newProgress();
    final var uploader =
        uploader(compactingOnFirstSegmentWrite(journal, 6L), journal)
            .progress(progress)
            .options(Options.DEFAULT.withMaxObjectBytes(300))
            .build();

    // when
    final var gap = uploadGap(uploader, 10L);

    // then - the entries skipped by the compaction surface as a gap
    final long uploadedIndex = progress.current().orElseThrow().index();
    assertThat(uploadedIndex).isLessThan(5L);
    assertThat(gap.expectedNextIndex()).isEqualTo(uploadedIndex + 1L);
    assertThat(gap.journalFirstIndex()).isEqualTo(6L);
    assertThat(gap.storeLastIndex()).hasValue(uploadedIndex);
  }

  @Test
  void shouldMarkNonContiguousWhenJournalHeadMovesPastNextIndexAndGapsAllowed() {
    // given - the journal is compacted up to 6 while the first segment is written
    final var journal = FakeJournal.withApplications(1, 10, 200);
    final var uploader =
        uploader(compactingOnFirstSegmentWrite(journal, 6L), journal)
            .options(Options.DEFAULT.withMaxObjectBytes(300).withAllowGaps(true))
            .build();

    // when
    final var result = upload(uploader, 10L);

    // then
    assertThat(result.position().index()).isEqualTo(10L);
    assertThat(result.position().contiguous()).isFalse();
  }

  @Test
  void shouldReportGapWhenReaderSkipsEntriesWhileReadingObject() {
    // given - once the first segment is written, the reader jumps to the head of a journal
    // compacted up to 6, like a reader whose segment was deleted under it
    final var journal = FakeJournal.withApplications(1, 10, 200);
    final var firstSegmentWritten = new AtomicBoolean(false);
    final var store = new HookedStore(new InMemoryObjectStore());
    store.afterSegmentWrite = () -> firstSegmentWritten.set(true);
    final var progress = newProgress();
    final var uploader =
        uploader(store, journal)
            .readers(
                () ->
                    new ForwardingJournalReader(journal.openReader()) {
                      @Override
                      public JournalRecord next() {
                        if (firstSegmentWritten.get() && getNextIndex() < 6L) {
                          journal.compactBefore(6L);
                          seek(6L);
                        }
                        return super.next();
                      }
                    })
            .progress(progress)
            .options(Options.DEFAULT.withMaxObjectBytes(300))
            .build();

    // when
    final var gap = uploadGap(uploader, 10L);

    // then
    assertThat(gap.journalFirstIndex()).isEqualTo(6L);
    assertThat(progress.current().orElseThrow().index()).isLessThan(5L);
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastTrailingEntriesBeforeSeekingBack() {
    // given - [App(1), App(2), Initial(3), Initial(4), App(5)] with 1 uploaded; the object up to
    // 4 ends on App(2), and the journal is compacted up to 5 as the uploader seeks back to the
    // trailing Initial(3)
    final var journal = FakeJournal.withApplications(1, 2);
    journal.appendInitial(3);
    journal.appendInitial(4);
    journal.appendApplications(5, 5);
    final var compacted = new AtomicBoolean(false);
    final var progress = newProgress();
    final var uploader =
        uploader(new InMemoryObjectStore(), journal)
            .readers(
                () ->
                    new ForwardingJournalReader(journal.openReader()) {
                      @Override
                      public long seek(final long index) {
                        if (index == 3L && compacted.compareAndSet(false, true)) {
                          journal.compactBefore(5L);
                        }
                        return super.seek(index);
                      }
                    })
            .progress(progress)
            .build();
    uploader.uploadUpTo(1L);

    // when
    final var gap = uploadGap(uploader, 4L);

    // then - the skipped entries surface as a gap instead of a contiguous continuation
    assertThat(compacted).isTrue();
    assertThat(gap.expectedNextIndex()).isEqualTo(2L);
    assertThat(gap.journalFirstIndex()).isEqualTo(5L);
    assertThat(progress.current().orElseThrow().index()).isEqualTo(1L);
  }

  @Test
  void shouldReportGapWhenJournalHeadMovesPastTargetWhileResolvingStart() {
    // given - 1..3 uploaded; a new leader's store recovery races with compaction up to 8
    final var inMemory = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    uploader(inMemory, journal).build().uploadUpTo(3L);

    // when - entries 4..7 are gone, so the upload up to 5 cannot be up to date
    final var gap =
        uploadGap(uploader(compactingOnFirstList(inMemory, journal, 8L), journal).build(), 5L);

    // then
    assertThat(gap.expectedNextIndex()).isEqualTo(4L);
    assertThat(gap.journalFirstIndex()).isEqualTo(8L);
  }

  @Test
  void shouldReportGapWhenReaderSegmentIsDeletedBeforeCheckingForEntriesToUpload() {
    // given - 1..3 uploaded; a new leader's store recovery races with compaction up to 8, which
    // deletes the segment its reader then seeks into
    final var inMemory = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 10);
    uploader(inMemory, journal).build().uploadUpTo(3L);
    final var uploader =
        uploader(compactingOnFirstList(inMemory, journal, 8L), journal)
            .readers(() -> new DeletedSegmentReader(journal))
            .build();

    // when - running out of entries at 4 is no sign of being caught up
    final var gap = uploadGap(uploader, 10L);

    // then
    assertThat(gap.expectedNextIndex()).isEqualTo(4L);
    assertThat(gap.journalFirstIndex()).isEqualTo(8L);
  }

  @Test
  void shouldReportGapWhenReaderSegmentIsDeletedAfterUploadingObject() {
    // given - the journal is compacted up to 6 while the first segment is written, deleting the
    // segment the reader then seeks into for the next object
    final var journal = FakeJournal.withApplications(1, 10, 200);
    final var progress = newProgress();
    final var uploader =
        uploader(compactingOnFirstSegmentWrite(journal, 6L), journal)
            .readers(() -> new DeletedSegmentReader(journal))
            .progress(progress)
            .options(Options.DEFAULT.withMaxObjectBytes(300))
            .build();

    // when
    final var gap = uploadGap(uploader, 10L);

    // then
    final long uploadedIndex = progress.current().orElseThrow().index();
    assertThat(uploadedIndex).isLessThan(5L);
    assertThat(gap.expectedNextIndex()).isEqualTo(uploadedIndex + 1L);
    assertThat(gap.journalFirstIndex()).isEqualTo(6L);
  }

  @Test
  void shouldPreserveNonContiguousFlagAcrossStoreRecoveryAfterClearingLocalProgress() {
    // given - uploads across a gap, then local progress is cleared
    final var journal = FakeJournal.withApplications(1, 12);
    final var progress = newProgress();
    final var uploader =
        uploader(new InMemoryObjectStore(), journal).progress(progress).allowGaps().build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);
    assertThat(upload(uploader, 10L).position().contiguous()).isFalse();
    progress.clearAt(1L);

    // when
    final var next = upload(uploader, 12L);

    // then
    assertThat(next.position().index()).isEqualTo(12L);
    assertThat(next.position().contiguous()).isFalse();
    assertThat(progress.current().orElseThrow().contiguous()).isFalse();
  }

  @Test
  void shouldMarkUploadsContiguousOnlyOnceConfirmedCheckpointSupersedesGap() {
    // given - 1..3 and, after a gap ending at 7, 7..10 uploaded; a new leader's journal still
    // holds every entry
    final var store = new InMemoryObjectStore();
    final var progress = newProgress();
    uploadAcrossGapUpTo10(store, progress);
    final var journal = FakeJournal.withApplications(1, 12);

    // when - the confirmed checkpoint at 5 lies before the gap's end
    final var beforeGapEnd = upload(gapUploader(store, journal, progress, 5L), 11L);

    // then
    assertThat(beforeGapEnd.position().contiguous()).isFalse();

    // when - a newer leader's confirmed checkpoint at 8 lies after it
    final var afterGapEnd = upload(gapUploader(store, journal, progress, 8L), 12L);

    // then
    assertThat(afterGapEnd.position().contiguous()).isTrue();
    assertThat(progress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldMarkRecoveredStoreTailContiguousOnlyOnceConfirmedCheckpointSupersedesGap() {
    // given - uploads across a gap up to 10, then leaders without local progress take over
    final var store = new InMemoryObjectStore();
    uploadAcrossGapUpTo10(store, newProgress());
    final var journal = FakeJournal.withApplications(1, 12);
    final var beforeGapEndProgress = newProgress();
    final var afterGapEndProgress = newProgress();

    // when - recovering the store tail with the confirmed checkpoint before / after the gap
    final var beforeGapEnd = gapUploader(store, journal, beforeGapEndProgress, 5L).uploadUpTo(10L);
    final var afterGapEnd = gapUploader(store, journal, afterGapEndProgress, 8L).uploadUpTo(10L);

    // then
    assertThat(beforeGapEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(beforeGapEndProgress.current().orElseThrow().contiguous()).isFalse();
    assertThat(afterGapEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(afterGapEndProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldKeepUploadsNonContiguousWhenConfirmedCheckpointEntryWasCompacted() {
    // given - uploads across a gap ending at 7; the new leader's journal starts at 11, so the
    // checkpoint index it reports is the pre-head sentinel 10, not a retained checkpoint entry
    final var store = new InMemoryObjectStore();
    final var progress = newProgress();
    uploadAcrossGapUpTo10(store, progress);
    final var journal = FakeJournal.withApplications(1, 12);
    journal.compactBefore(11L);

    // when
    final var result = upload(gapUploader(store, journal, progress, 10L), 12L);

    // then
    assertThat(result.position().contiguous()).isFalse();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void shouldLetNewerCheckpointSupersedeStaleNonContiguousProgressOverMarkerlessStoreTail(
      final boolean restart) {
    // given - uploads across a gap up to 10; a later leader with the checkpoint at 8 uploaded
    // 11..12 contiguously, but this replica missed that and still holds non-contiguous progress
    final var store = new InMemoryObjectStore();
    final var progress = FileUploadProgress.open(dir);
    uploadAcrossGapUpTo10(store, progress);
    final var staleProgress = restart ? FileUploadProgress.open(dir) : progress;
    final var journal = FakeJournal.withApplications(1, 14);
    assertThat(upload(gapUploader(store, journal, newProgress(), 8L), 12L).position().contiguous())
        .isTrue();
    final var checkpoint = new AtomicLong(8L);
    final var uploader =
        uploader(store, journal)
            .progress(staleProgress)
            .initialStart(() -> InitialUploadStart.of(checkpoint.get()))
            .allowGaps()
            .build();

    // when - the checkpoint at 8 lies before the progress at 10 that bounds the gap
    final var beforeBound = upload(uploader, 13L);

    // then
    assertThat(beforeBound.position().contiguous()).isFalse();

    // when - a newer checkpoint at 13 lies after it
    checkpoint.set(13L);
    final var afterBound = upload(uploader, 14L);

    // then
    assertThat(afterBound.position().contiguous()).isTrue();
    assertThat(staleProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldLetNewerCheckpointSupersedeStaleNonContiguousProgressWhenRecoveringStoreTail() {
    // given - like above, but compaction already removed the entries after the stale progress
    final var store = new InMemoryObjectStore();
    final var staleProgress = newProgress();
    uploadAcrossGapUpTo10(store, staleProgress);
    final var journal = FakeJournal.withApplications(1, 14);
    gapUploader(store, journal, newProgress(), 8L).uploadUpTo(12L);
    journal.compactBefore(13L);

    // when - the retained checkpoint at 13 lies after the stale progress at 10
    final var result = upload(gapUploader(store, journal, staleProgress, 13L), 14L);

    // then
    assertThat(result.position().contiguous()).isTrue();
  }

  @Test
  void shouldBoundGapOfNonContiguousMarkerWithoutIndexByItsSegment() throws IOException {
    // given - the store tail 8..10 is marked non-contiguous without the index since which
    final var store = new InMemoryObjectStore();
    final var journal = FakeJournal.withApplications(1, 12);
    final var segment = new ByteArrayOutputStream();
    try (final var writer =
        BackupSegmentWriter.open(
            segment,
            LOG_ID,
            HISTORY_ID,
            BackupSegmentWriter.Options.DEFAULT.withExtraMetadata(
                Map.of(BackupSegmentMetadataKeys.NON_CONTIGUOUS, new byte[Long.BYTES])))) {
      for (long i = 8; i <= 10; i++) {
        writer.append(journal.serializedRecord(i));
      }
      writer.finish();
    }
    store.put(
        LOG_ID.historyManifestKey(HISTORY_ID),
        HistoryManifest.root(HISTORY_ID, LOG_ID.partitionId(), Instant.EPOCH).toJson());
    store.put(BackupSegmentKey.random(LOG_ID, HISTORY_ID, 10L).key(), segment.toByteArray());
    final var beforeEndProgress = newProgress();
    final var atEndProgress = newProgress();

    // when - recovering it with the confirmed checkpoint before / at its end
    final var beforeEnd = gapUploader(store, journal, beforeEndProgress, 9L).uploadUpTo(10L);
    final var atEnd = gapUploader(store, journal, atEndProgress, 10L).uploadUpTo(10L);

    // then
    assertThat(beforeEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(beforeEndProgress.current().orElseThrow().contiguous()).isFalse();
    assertThat(atEnd).isEqualTo(new UploadResult.UpToDate(10L));
    assertThat(atEndProgress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldSupersedeRecoveredGapWithConfirmedCheckpointRatherThanUploadStart() {
    // given - 51..55 and, after compacting away 56..59, 60..100 uploaded non-contiguously
    final var store = new InMemoryObjectStore();
    final var gapJournal = FakeJournal.withApplications(51, 100);
    final var writer = uploader(store, gapJournal).allowGaps().build();
    writer.uploadUpTo(55L);
    gapJournal.compactBefore(60L);
    assertThat(upload(writer, 100L).position().contiguous()).isFalse();
    // a new leader without local progress still holds 51..125 and the checkpoint at 120
    final var progress = newProgress();
    final var uploader =
        uploader(store, FakeJournal.withApplications(51, 125))
            .progress(progress)
            .initialStart(new InitialUploadStart(51L, 120L))
            .allowGaps()
            .build();

    // when
    final var result = upload(uploader, 125L);

    // then - the checkpoint at 120 lies after the gap's end at 60, the upload start at 51 does not
    assertThat(result.position().index()).isEqualTo(125L);
    assertThat(result.position().contiguous()).isTrue();
    assertThat(progress.current().orElseThrow().contiguous()).isTrue();
  }

  @Test
  void shouldReportOldestPendingRecordAgeAndHeldBytesAcrossOutageCatchupAndRecordlessTail() {
    // given - the oldest pending record is 3600s older than the clock
    final var store = new HookedStore(new InMemoryObjectStore());
    final var storeDown = new AtomicBoolean(true);
    store.beforeList =
        () -> {
          if (storeDown.get()) {
            throw new IllegalStateException("initial store outage");
          }
        };
    final var journal = FakeJournal.withApplications(1, 2);
    final var metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), () -> Instant.ofEpochMilli(3_601_000L));
    final var uploader = uploader(store, journal).metrics(metrics).build();

    // when
    assertThatThrownBy(() -> uploader.uploadUpTo(Long.MAX_VALUE))
        .hasMessageContaining("initial store outage");

    // then
    assertThat(metrics.lagBytes()).isGreaterThan(0L);
    assertThat(metrics.heldLogBytes()).isGreaterThan(0L);
    assertThat(metrics.lagSeconds()).isEqualTo(3_600.0);

    // when
    storeDown.set(false);
    uploader.uploadUpTo(Long.MAX_VALUE);

    // then
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.lagSeconds()).isZero();
    assertThat(metrics.heldLogBytes()).isZero();

    // when - a trailing recordless entry is uploaded
    journal.appendInitial(3);
    uploader.uploadUpTo(Long.MAX_VALUE);

    // then - nothing lags, but the recordless entry after position 20 stays held
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.heldLogBytes()).isEqualTo(journal.entrySize(3));
  }

  @Test
  void shouldCountRecordlessJournalHeadAsHeldOnceUploadedPositionWasCompacted() {
    // given - [App(1), Initial(2), Initial(3)] uploaded, then the application entry is compacted
    final var journal = FakeJournal.withApplications(1, 1);
    journal.appendInitial(2);
    journal.appendInitial(3);
    final var metrics = new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    final var uploader = uploader(new InMemoryObjectStore(), journal).metrics(metrics).build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(2L);

    // when
    uploader.uploadUpTo(3L);

    // then - both retained recordless entries are held by the uploaded position 10
    assertThat(metrics.lagBytes()).isZero();
    assertThat(metrics.heldLogBytes()).isEqualTo(journal.entrySize(2) + journal.entrySize(3));
  }

  @Test
  void shouldRestoreInterruptFlagAndUnlockWhenInterruptedWaitingForCompressionBudget()
      throws Exception {
    // given - another compressor holds the only permit of the shared budget
    final var store = new InMemoryObjectStore();
    final var budget = BackupCompressionBudget.withConcurrency(1);
    final var permitHeld = new CountDownLatch(1);
    final var releasePermit = new CompletableFuture<Void>();
    try (final var otherCompressor = BackupCompressor.create(budget, () -> null, 1, "other-");
        final var compressor = BackupCompressor.create(budget, () -> null, 1, "uploader-")) {
      // release the permit before closing the compressors, which wait for their workers to exit
      try {
        final var holder =
            Thread.ofPlatform()
                .start(
                    () -> {
                      try {
                        otherCompressor.compress(
                            () -> {
                              permitHeld.countDown();
                              return awaitRelease(releasePermit);
                            });
                      } catch (final IOException e) {
                        throw new UncheckedIOException(e);
                      }
                    });
        assertThat(permitHeld.await(5, TimeUnit.SECONDS)).isTrue();
        final var uploader =
            uploader(store, FakeJournal.withApplications(1, 1)).compressor(compressor).build();

        // when - an upload blocked on the compression budget is interrupted
        final var failure = new AtomicReference<Throwable>();
        final var interruptedFlag = new AtomicBoolean(false);
        final var worker = startUpload(uploader, failure, interruptedFlag);
        awaitCondition(() -> worker.getState() == Thread.State.WAITING);
        worker.interrupt();
        worker.join(5_000L);
        releasePermit.complete(null);
        holder.join(5_000L);

        // then - interrupt flag kept, InterruptedIOException surfaced, upload lock released
        assertThat(interruptedFlag).isTrue();
        assertThat(failure.get()).isInstanceOf(UncheckedIOException.class);
        assertThat(failure.get().getCause()).isInstanceOf(InterruptedIOException.class);
        assertThat(store.list("", null, 100))
            .extracting(StoredObject::key)
            .noneMatch(key -> key.endsWith(".seg"));
        final var nextResult = new AtomicReference<UploadResult>();
        final var otherThread =
            Thread.ofPlatform().start(() -> nextResult.set(uploader.uploadUpTo(1L)));
        otherThread.join(5_000L);
        assertThat(nextResult.get()).isInstanceOf(UploadResult.Uploaded.class);
      } finally {
        releasePermit.complete(null);
      }
    }
  }

  @Test
  void shouldStopWaitingForRunningUploadWhenInterrupted() throws Exception {
    // given - a first upload blocks on its first store write
    final var writeEntered = new CountDownLatch(1);
    final var releaseWrite = new CountDownLatch(1);
    final var store = new HookedStore(new InMemoryObjectStore());
    store.beforeWrite =
        () -> {
          writeEntered.countDown();
          try {
            releaseWrite.await(10, TimeUnit.SECONDS);
          } catch (final InterruptedException e) {
            Thread.currentThread().interrupt();
          }
        };
    final var uploader = uploader(store, FakeJournal.withApplications(1, 1)).build();
    final var firstResult = new AtomicReference<UploadResult>();
    final var first = Thread.ofPlatform().start(() -> firstResult.set(uploader.uploadUpTo(1L)));
    try {
      assertThat(writeEntered.await(5, TimeUnit.SECONDS)).isTrue();
      final var failure = new AtomicReference<Throwable>();
      final var interruptedFlag = new AtomicBoolean(false);
      final var waiter = startUpload(uploader, failure, interruptedFlag);
      awaitCondition(
          () ->
              waiter.getState() == Thread.State.WAITING
                  || waiter.getState() == Thread.State.BLOCKED);

      // when
      waiter.interrupt();
      waiter.join(5_000L);

      // then - the waiter left promptly while the first upload still runs
      assertThat(waiter.isAlive()).isFalse();
      assertThat(first.isAlive()).isTrue();
      assertThat(failure.get()).isInstanceOf(UncheckedIOException.class);
      assertThat(failure.get().getCause()).isInstanceOf(InterruptedIOException.class);
      assertThat(interruptedFlag).isTrue();
    } finally {
      releaseWrite.countDown();
      first.join(5_000L);
    }
    assertThat(firstResult.get()).isInstanceOf(UploadResult.Uploaded.class);
  }

  @Property(tries = 25)
  void shouldPreserveGapFreeLogAcrossArbitraryAppendsFailoversAndCompactions(
      @ForAll("steps") final List<Step> steps) throws IOException {
    // given
    dir = Files.createTempDirectory("log-uploader-prop");
    try {
      final var store = new InMemoryObjectStore();
      final var journal = new FakeJournal();
      final var progress = newProgress();
      final var uploader =
          uploader(store, journal)
              .progress(progress)
              .options(Options.DEFAULT.withMaxObjectBytes(600).withMaxFrameBytes(300))
              .build();
      long nextIndex = 1L;
      long nextPosition = 1L;
      long clearPosition = 0L;
      final List<Long> appendedIndices = new ArrayList<>();

      // when
      for (final Step step : steps) {
        switch (step) {
          case Step.Append(final boolean application) -> {
            if (application) {
              journal.appendApplication(nextIndex, nextPosition, nextIndex * 100L, 120);
              nextPosition += 1L;
            } else {
              journal.appendInitial(nextIndex);
            }
            appendedIndices.add(nextIndex++);
          }
          case Step.Upload() -> uploader.uploadUpTo(Long.MAX_VALUE);
          case Step.CompactToUploaded() -> {
            final var uploaded = progress.current();
            if (uploaded.isPresent() && uploaded.get().index() < nextIndex - 1L) {
              journal.compactBefore(uploaded.get().index() + 1L);
            }
          }
          case Step.DropLocalProgress() -> progress.clearAt(++clearPosition);
        }
      }
      uploader.uploadUpTo(Long.MAX_VALUE);

      // then
      assertThat(uploadedIndices(store).stream().distinct().sorted().toList())
          .isEqualTo(appendedIndices);
    } finally {
      deleteRecursive(dir);
    }
  }

  @Provide
  Arbitrary<List<Step>> steps() {
    return Arbitraries.<Step>frequencyOf(
            Tuple.of(5, Arbitraries.just(new Step.Append(true))),
            Tuple.of(2, Arbitraries.just(new Step.Append(false))),
            Tuple.of(3, Arbitraries.just(new Step.Upload())),
            Tuple.of(2, Arbitraries.just(new Step.CompactToUploaded())),
            Tuple.of(1, Arbitraries.just(new Step.DropLocalProgress())))
        .list()
        .ofMinSize(1)
        .ofMaxSize(30);
  }

  private UploaderBuilder uploader(final ObjectStore store, final FakeJournal journal) {
    return new UploaderBuilder(store, journal::openReader);
  }

  private FileUploadProgress newProgress() {
    return FileUploadProgress.open(dir.resolve("progress-" + UUID.randomUUID()));
  }

  /** Uploads 1..3 and, after compacting away 4..6, 7..10 with gaps allowed. */
  private void uploadAcrossGapUpTo10(final ObjectStore store, final UploadProgress progress) {
    final var journal = FakeJournal.withApplications(1, 10);
    final var uploader = uploader(store, journal).progress(progress).allowGaps().build();
    uploader.uploadUpTo(3L);
    journal.compactBefore(7L);
    assertThat(upload(uploader, 10L).position().contiguous()).isFalse();
  }

  /** An uploader allowing gaps whose latest confirmed checkpoint is at {@code checkpointIndex}. */
  private LogUploader gapUploader(
      final ObjectStore store,
      final FakeJournal journal,
      final UploadProgress progress,
      final long checkpointIndex) {
    return uploader(store, journal)
        .progress(progress)
        .checkpoint(checkpointIndex)
        .allowGaps()
        .build();
  }

  /** Uploads one application entry as a single segment of {@code partitionId} and returns it. */
  private byte[] singleSegment(final int partitionId, final long index, final long position) {
    final var store = new InMemoryObjectStore();
    final var journal = new FakeJournal();
    journal.appendApplication(index, position, index * 1_000L);
    uploader(store, journal).partition(partitionId).build().uploadUpTo(index);
    final var segmentKey =
        store.list("", null, 100).stream()
            .map(StoredObject::key)
            .filter(key -> key.endsWith(".seg"))
            .findFirst()
            .orElseThrow();
    return store.get(segmentKey).orElseThrow();
  }

  private static UploadResult.Uploaded upload(final LogUploader uploader, final long targetIndex) {
    final var result = uploader.uploadUpTo(targetIndex);
    assertThat(result).isInstanceOf(UploadResult.Uploaded.class);
    return (UploadResult.Uploaded) result;
  }

  private static UploadGapException uploadGap(final LogUploader uploader, final long targetIndex) {
    final var thrown = catchThrowable(() -> uploader.uploadUpTo(targetIndex));
    assertThat(thrown).isInstanceOf(UploadGapException.class);
    return (UploadGapException) thrown;
  }

  private static HistoryInfo randomHistory() {
    return new HistoryInfo(CLUSTER_ID, TENANT_ID, UUID.randomUUID(), Instant.EPOCH);
  }

  private static List<String> segmentKeys(final ObjectStore store) {
    return store.list(LOG_ID.segmentsPrefix(HISTORY_ID), null, 1000).stream()
        .map(StoredObject::key)
        .toList();
  }

  private static List<BackupSegmentFooter> footers(final ObjectStore store) throws IOException {
    final var footers = new ArrayList<BackupSegmentFooter>();
    for (final String key : segmentKeys(store)) {
      footers.add(BackupSegmentFooter.decode(store.get(key).orElseThrow()));
    }
    return footers;
  }

  /** Returns the indices of every entry uploaded to the test history, in key order. */
  private static List<Long> uploadedIndices(final ObjectStore store) throws IOException {
    final var indices = new ArrayList<Long>();
    for (final StoredObject obj : store.list(LOG_ID.segmentsPrefix(HISTORY_ID), null, 1000)) {
      final var segment =
          BackupSegment.open(
              obj.size(),
              (offset, length) ->
                  store.getRange(obj.key(), offset, Math.toIntExact(length)).orElseThrow());
      try (final var cursor = segment.openEntriesFrom(0L)) {
        for (var view = cursor.next(); view != null; view = cursor.next()) {
          indices.add(view.index());
        }
      }
    }
    return indices;
  }

  /**
   * Returns a store that compacts {@code journal} up to {@code newFirstIndex} on a segment write.
   */
  private static ObjectStore compactingOnFirstSegmentWrite(
      final FakeJournal journal, final long newFirstIndex) {
    final var store = new HookedStore(new InMemoryObjectStore());
    final var compacted = new AtomicBoolean(false);
    store.afterSegmentWrite =
        () -> {
          if (compacted.compareAndSet(false, true)) {
            journal.compactBefore(newFirstIndex);
          }
        };
    return store;
  }

  /**
   * Returns a store that compacts {@code journal} up to {@code newFirstIndex} on its first list.
   */
  private static ObjectStore compactingOnFirstList(
      final ObjectStore delegate, final FakeJournal journal, final long newFirstIndex) {
    final var store = new HookedStore(delegate);
    final var compacted = new AtomicBoolean(false);
    store.beforeList =
        () -> {
          if (compacted.compareAndSet(false, true)) {
            journal.compactBefore(newFirstIndex);
          }
        };
    return store;
  }

  /**
   * Delegates to {@code delegate}, running {@code interference} once right after {@code delegate}
   * first accepts an advance, e.g. a clear racing with the uploader reading the recorded progress.
   */
  private static UploadProgress interferingAfterFirstAdvance(
      final UploadProgress delegate, final Runnable interference) {
    final var interfered = new AtomicBoolean();
    return new ForwardingUploadProgress(delegate) {
      @Override
      public boolean advanceIfClearedAt(
          final UploadedPosition progress,
          final long expectedClearedAtPosition,
          final long generation) {
        final boolean accepted =
            super.advanceIfClearedAt(progress, expectedClearedAtPosition, generation);
        if (accepted && !interfered.getAndSet(true)) {
          interference.run();
        }
        return accepted;
      }
    };
  }

  private static JournalReader compressionCheckingReader(
      final FakeJournal journal, final String workerPrefix, final AtomicBoolean readInside) {
    return new ForwardingJournalReader(journal.openReader()) {
      @Override
      public JournalRecord next() {
        readInside.compareAndSet(false, isCompressorWorker(workerPrefix));
        return super.next();
      }
    };
  }

  private static BackupCompressor singleWorkerCompressor(final String workerPrefix) {
    return BackupCompressor.create(
        BackupCompressionBudget.withConcurrency(1), () -> null, 1, workerPrefix);
  }

  private static boolean isCompressorWorker(final String workerPrefix) {
    return Thread.currentThread().getName().startsWith(workerPrefix);
  }

  private static boolean compressorWorkerExists(final String workerPrefix) {
    return Thread.getAllStackTraces().keySet().stream()
        .anyMatch(thread -> thread.getName().startsWith(workerPrefix));
  }

  private static Thread startUpload(
      final LogUploader uploader,
      final AtomicReference<Throwable> failure,
      final AtomicBoolean interruptedFlag) {
    return Thread.ofPlatform()
        .start(
            () -> {
              try {
                uploader.uploadUpTo(1L);
              } catch (final Throwable t) {
                failure.set(t);
                interruptedFlag.set(Thread.currentThread().isInterrupted());
              }
            });
  }

  private static void awaitCondition(final BooleanSupplier condition) {
    final long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (!condition.getAsBoolean()) {
      assertThat(System.nanoTime()).as("Timed out waiting for condition").isLessThan(deadline);
      LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
    }
  }

  /** Waits interruptibly and boundedly, so closing the compressor can always stop the task. */
  private static Void awaitRelease(final CompletableFuture<Void> release) throws IOException {
    try {
      return release.get(10, TimeUnit.SECONDS);
    } catch (final InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("Interrupted while holding the compression permit");
    } catch (final ExecutionException | TimeoutException e) {
      throw new IOException(e);
    }
  }

  private static void deleteRecursive(final Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (final var walk = Files.walk(root)) {
      for (final Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }

  sealed interface Step {
    record Append(boolean application) implements Step {}

    record Upload() implements Step {}

    record CompactToUploaded() implements Step {}

    record DropLocalProgress() implements Step {}
  }

  @Nested
  @ResourceLock("GlobalOpenTelemetry")
  class Tracing {
    @RegisterExtension static final OpenTelemetryExtension OTEL = OpenTelemetryExtension.create();

    @Test
    void shouldGroupUploadsAndReplicationUnderOneSpanAndSkipIdleTicks() {
      // given
      final var telemetry = OTEL.getOpenTelemetry();
      final var store = new TracingObjectStore(new InMemoryObjectStore(), telemetry);
      final var uploader =
          uploader(store, FakeJournal.withApplications(1, 3, 400))
              .options(Options.DEFAULT.withMaxObjectBytes(500).withMaxFrameBytes(500))
              .build(telemetry);

      // when
      final var result = upload(uploader, Long.MAX_VALUE);
      uploader.uploadUpTo(Long.MAX_VALUE);

      // then
      assertThat(result.objectsWritten()).isGreaterThan(1);
      final var spans = OTEL.getSpans();
      final var batches =
          spans.stream()
              .filter(span -> span.getName().equals("camunda.backup.log_upload"))
              .toList();
      assertThat(batches).hasSize(1);
      final var batch = batches.getFirst();
      assertThat(batch.getAttributes().get(AttributeKey.longKey("camunda.partition.id")))
          .isEqualTo(1L);
      assertThat(batch.getAttributes().get(AttributeKey.longKey("camunda.backup.first_index")))
          .isEqualTo(1L);
      assertThat(batch.getAttributes().get(AttributeKey.longKey("camunda.backup.last_index")))
          .isEqualTo(3L);
      assertThat(spans)
          .filteredOn(span -> span.getParentSpanId().equals(batch.getSpanId()))
          .extracting(span -> span.getName())
          .contains("objectstore.head", "objectstore.put", "objectstore.await_replication");
      assertThat(Span.current().getSpanContext().isValid()).isFalse();
    }

    @Test
    void shouldNotReportJournalCompactionAsAnUploadError() {
      // given - compaction during the first write forces the uploader to retry
      final var journal = FakeJournal.withApplications(1, 10, 200);
      final var uploader =
          uploader(compactingOnFirstSegmentWrite(journal, 6L), journal)
              .options(Options.DEFAULT.withMaxObjectBytes(300).withAllowGaps(true))
              .build(OTEL.getOpenTelemetry());

      // when
      final var result = upload(uploader, 10L);

      // then
      assertThat(result.position().index()).isEqualTo(10L);
      assertThat(OTEL.getSpans())
          .hasSize(2)
          .allSatisfy(
              span -> {
                assertThat(span.getStatus().getStatusCode()).isNotEqualTo(StatusCode.ERROR);
                assertThat(span.getEvents()).isEmpty();
              });
    }

    @Test
    void shouldEndFailedBatchWithoutReportingUnreplicatedIndices() {
      // given
      final var store = new HookedStore(new InMemoryObjectStore());
      store.onAwait =
          keys -> {
            throw new IllegalStateException("replication timeout");
          };
      final var uploader =
          uploader(store, FakeJournal.withApplications(1, 1)).build(OTEL.getOpenTelemetry());

      // when
      assertThatThrownBy(() -> uploader.uploadUpTo(1L)).hasMessage("replication timeout");

      // then
      assertThat(OTEL.getSpans())
          .singleElement()
          .satisfies(
              span -> {
                assertThat(span.getStatus().getStatusCode()).isEqualTo(StatusCode.ERROR);
                assertThat(
                        span.getAttributes().get(AttributeKey.longKey("camunda.backup.last_index")))
                    .isNull();
              });
      assertThat(Span.current().getSpanContext().isValid()).isFalse();
    }
  }

  /** Builds a {@link LogUploader} with test defaults, so each test only sets what it observes. */
  private final class UploaderBuilder {
    private final ObjectStore store;
    private Supplier<JournalReader> readers;
    private int partitionId = PARTITION_ID;
    private @Nullable UploadProgress progress;
    private Consumer<UploadedPosition> listener = ignored -> {};
    private HistorySupplier history = new DeterministicHistorySupplier(CLUSTER_ID, TENANT_ID);
    private Supplier<InitialUploadStart> initialStart = () -> InitialUploadStart.FROM_HEAD;
    private BackupCompressor compressor = COMPRESSOR;
    private LogUploadMetrics metrics =
        new LogUploadMetrics(new SimpleMeterRegistry(), InstantSource.system());
    private Options options = Options.DEFAULT;
    private int listPageSize = 1000;

    private UploaderBuilder(final ObjectStore store, final Supplier<JournalReader> readers) {
      this.store = store;
      this.readers = readers;
    }

    UploaderBuilder readers(final Supplier<JournalReader> readers) {
      this.readers = readers;
      return this;
    }

    UploaderBuilder partition(final int partitionId) {
      this.partitionId = partitionId;
      return this;
    }

    UploaderBuilder progress(final UploadProgress progress) {
      this.progress = progress;
      return this;
    }

    UploaderBuilder listener(final Consumer<UploadedPosition> listener) {
      this.listener = listener;
      return this;
    }

    UploaderBuilder history(final HistorySupplier history) {
      this.history = history;
      return this;
    }

    UploaderBuilder initialStart(final Supplier<InitialUploadStart> initialStart) {
      this.initialStart = initialStart;
      return this;
    }

    UploaderBuilder initialStart(final InitialUploadStart initialStart) {
      return initialStart(() -> initialStart);
    }

    /** Starts uploading at the latest confirmed checkpoint {@code index}. */
    UploaderBuilder checkpoint(final long index) {
      return initialStart(InitialUploadStart.of(index));
    }

    UploaderBuilder compressor(final BackupCompressor compressor) {
      this.compressor = compressor;
      return this;
    }

    UploaderBuilder metrics(final LogUploadMetrics metrics) {
      this.metrics = metrics;
      return this;
    }

    UploaderBuilder options(final Options options) {
      this.options = options;
      return this;
    }

    UploaderBuilder allowGaps() {
      return options(options.withAllowGaps(true));
    }

    UploaderBuilder listPageSize(final int listPageSize) {
      this.listPageSize = listPageSize;
      return this;
    }

    LogUploader build() {
      return build(OpenTelemetry.noop());
    }

    LogUploader build(final OpenTelemetry openTelemetry) {
      return new LogUploader(
          partitionId,
          store,
          readers,
          progress != null ? progress : newProgress(),
          listener,
          history,
          initialStart,
          compressor,
          dir.resolve("scratch"),
          metrics,
          options,
          openTelemetry,
          listPageSize);
    }
  }

  /** Forwards to {@code delegate} and records or intercepts the calls tests observe. */
  private static final class HookedStore extends ForwardingObjectStore {
    final AtomicInteger puts = new AtomicInteger();
    final AtomicInteger lists = new AtomicInteger();
    final List<@Nullable String> listStartAfters = new ArrayList<>();
    final List<Long> listedIndices = new ArrayList<>();
    final List<String> rangeReads = new ArrayList<>();
    final List<List<String>> awaited = new ArrayList<>();
    Runnable beforeWrite = () -> {};
    Runnable afterSegmentWrite = () -> {};
    Runnable beforeList = () -> {};
    Consumer<Collection<String>> onAwait = keys -> {};

    HookedStore(final ObjectStore delegate) {
      super(delegate);
    }

    @Override
    public void put(final String key, final byte[] content) {
      beforeWrite();
      super.put(key, content);
      afterWrite(key);
    }

    @Override
    public void putFile(final String key, final Path file) {
      beforeWrite();
      super.putFile(key, file);
      afterWrite(key);
    }

    // ForwardingObjectStore forwards putStagedFile directly, bypassing putFile above.
    @Override
    public void putStagedFile(final String key, final Path file) {
      beforeWrite();
      super.putStagedFile(key, file);
      afterWrite(key);
    }

    @Override
    public List<StoredObject> list(
        final String prefix, final @Nullable String startAfter, final int limit) {
      lists.incrementAndGet();
      beforeList.run();
      final var listed = super.list(prefix, startAfter, limit);
      listStartAfters.add(startAfter);
      listed.forEach(
          o -> BackupSegmentKey.tryParse(o.key()).ifPresent(k -> listedIndices.add(k.lastIndex())));
      return listed;
    }

    @Override
    public Optional<byte[]> getRange(final String key, final long offset, final int length) {
      rangeReads.add(key);
      return super.getRange(key, offset, length);
    }

    @Override
    public void awaitReplication(final Collection<String> keys) {
      awaited.add(List.copyOf(keys));
      onAwait.accept(keys);
      super.awaitReplication(keys);
    }

    private void beforeWrite() {
      puts.incrementAndGet();
      beforeWrite.run();
    }

    private void afterWrite(final String key) {
      if (key.endsWith(".seg")) {
        afterSegmentWrite.run();
      }
    }
  }

  /** Forwards every call to {@code delegate}, so tests override only the calls they observe. */
  private static class ForwardingUploadProgress implements UploadProgress {
    private final UploadProgress delegate;

    ForwardingUploadProgress(final UploadProgress delegate) {
      this.delegate = delegate;
    }

    @Override
    public Optional<UploadedPosition> current() {
      return delegate.current();
    }

    @Override
    public Optional<UploadedPosition> verified() {
      return delegate.verified();
    }

    @Override
    public void beginTerm(final BooleanSupplier stillCurrent) {
      delegate.beginTerm(stillCurrent);
    }

    @Override
    public long generation() {
      return delegate.generation();
    }

    @Override
    public long clearedAtPosition() {
      return delegate.clearedAtPosition();
    }

    @Override
    public boolean advance(final UploadedPosition progress) {
      return delegate.advance(progress);
    }

    @Override
    public void reset(final UploadedPosition progress) {
      delegate.reset(progress);
    }

    @Override
    public void clearAt(final long clearPosition) {
      delegate.clearAt(clearPosition);
    }

    @Override
    public void applyReplicated(final UploadedPosition progress, final long clearedAtPosition) {
      delegate.applyReplicated(progress, clearedAtPosition);
    }

    @Override
    public boolean advanceIfClearedAt(
        final UploadedPosition progress,
        final long expectedClearedAtPosition,
        final long generation) {
      return delegate.advanceIfClearedAt(progress, expectedClearedAtPosition, generation);
    }

    @Override
    public boolean resetIfClearedAt(
        final UploadedPosition progress,
        final long expectedClearedAtPosition,
        final long generation) {
      return delegate.resetIfClearedAt(progress, expectedClearedAtPosition, generation);
    }

    @Override
    public boolean clearIfMismatchedHistoryAndClearedAt(
        final String activeHistoryId, final long expectedClearedAtPosition, final long generation) {
      return delegate.clearIfMismatchedHistoryAndClearedAt(
          activeHistoryId, expectedClearedAtPosition, generation);
    }
  }

  /** Forwards every call to {@code delegate}, so tests override only the calls they observe. */
  private static class ForwardingJournalReader implements JournalReader {
    private final JournalReader delegate;

    ForwardingJournalReader(final JournalReader delegate) {
      this.delegate = delegate;
    }

    @Override
    public long seek(final long index) {
      return delegate.seek(index);
    }

    @Override
    public long seekToFirst() {
      return delegate.seekToFirst();
    }

    @Override
    public long seekToLast() {
      return delegate.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      return delegate.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      return delegate.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return delegate.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return delegate.bytesUntilEnd();
    }

    @Override
    public boolean hasNext() {
      return delegate.hasNext();
    }

    @Override
    public JournalRecord next() {
      return delegate.next();
    }

    @Override
    public void close() {
      delegate.close();
    }
  }

  /**
   * Models a reader whose segment compaction deleted right after it sought into it: seeking to a
   * compacted index still lands on it, but there is no next entry until it seeks to the head.
   */
  private static final class DeletedSegmentReader extends ForwardingJournalReader {
    private static final long NONE = -1L;
    private final FakeJournal journal;
    private long deletedIndex = NONE;

    DeletedSegmentReader(final FakeJournal journal) {
      super(journal.openReader());
      this.journal = journal;
    }

    @Override
    public long seek(final long index) {
      if (index < journal.firstIndex()) {
        deletedIndex = index;
        return index;
      }
      deletedIndex = NONE;
      return super.seek(index);
    }

    @Override
    public long seekToFirst() {
      deletedIndex = NONE;
      return super.seekToFirst();
    }

    @Override
    public long seekToLast() {
      deletedIndex = NONE;
      return super.seekToLast();
    }

    @Override
    public long seekToAsqn(final long asqn) {
      deletedIndex = NONE;
      return super.seekToAsqn(asqn);
    }

    @Override
    public long seekToAsqn(final long asqn, final long indexUpperBound) {
      deletedIndex = NONE;
      return super.seekToAsqn(asqn, indexUpperBound);
    }

    @Override
    public long getNextIndex() {
      return deletedIndex != NONE ? deletedIndex : super.getNextIndex();
    }

    @Override
    public long bytesUntilEnd() {
      return deletedIndex != NONE ? 0L : super.bytesUntilEnd();
    }

    @Override
    public boolean hasNext() {
      return deletedIndex == NONE && super.hasNext();
    }

    @Override
    public JournalRecord next() {
      if (deletedIndex != NONE) {
        throw new NoSuchElementException("Segment of index " + deletedIndex + " was deleted");
      }
      return super.next();
    }
  }
}
