/*
 * Copyright 2017-present Open Networking Foundation
 * Copyright © 2020 camunda services GmbH (info@camunda.com)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.camunda.zeebe.journal.file;

import static com.google.common.base.Preconditions.checkArgument;
import static com.google.common.base.Preconditions.checkNotNull;
import static java.util.Objects.requireNonNull;

import io.camunda.zeebe.journal.JournalMetaStore;
import io.camunda.zeebe.journal.StickyFlushFailure;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.jspecify.annotations.Nullable;

/** Raft log builder. */
@SuppressWarnings("UnusedReturnValue")
public class SegmentedJournalBuilder {

  /** Journal flushes taking longer than this are logged as slow, unless configured otherwise. */
  public static final Duration DEFAULT_SLOW_FLUSH_THRESHOLD = Duration.ofSeconds(1);

  // file deletion blocks, so it must not use the common pool, which segment preparation also uses;
  // idle threads end, so the pool needs no shutdown
  private static final Executor SEGMENT_DELETION_EXECUTOR =
      Executors.newCachedThreadPool(
          Thread.ofPlatform().name("zeebe-journal-segment-deletion-", 0).daemon().factory());
  private static final String DEFAULT_NAME = "journal";
  private static final String DEFAULT_DIRECTORY = System.getProperty("user.dir");
  private static final int DEFAULT_MAX_SEGMENT_SIZE = 1024 * 1024 * 32;
  private static final long DEFAULT_MIN_FREE_DISK_SPACE = 1024L * 1024 * 1024;
  private static final int DEFAULT_JOURNAL_INDEX_DENSITY = 100;
  private static final boolean DEFAULT_PREALLOCATE_SEGMENT_FILES = true;

  // impossible value to make it clear it's unset
  private static final int DEFAULT_PARTITION_ID = -1;

  protected String name = DEFAULT_NAME;
  protected Path directory = Path.of(DEFAULT_DIRECTORY);
  protected int maxSegmentSize = DEFAULT_MAX_SEGMENT_SIZE;

  private long freeDiskSpace = DEFAULT_MIN_FREE_DISK_SPACE;
  private int journalIndexDensity = DEFAULT_JOURNAL_INDEX_DENSITY;
  private int partitionId = DEFAULT_PARTITION_ID;

  private @Nullable JournalMetaStore journalMetaStore;
  private final MeterRegistry meterRegistry;
  private SegmentAllocator segmentAllocator = SegmentAllocator.defaultAllocator();
  private Duration slowFlushThreshold = DEFAULT_SLOW_FLUSH_THRESHOLD;
  private StickyFlushFailure flushFailure = new StickyFlushFailure();

  SegmentedJournalBuilder(final MeterRegistry meterRegistry) {
    this.meterRegistry = meterRegistry;
  }

  /**
   * Sets the storage name.
   *
   * @param name The storage name.
   * @return The storage builder.
   */
  public SegmentedJournalBuilder withName(final String name) {
    this.name = checkNotNull(name, "name cannot be null");
    return this;
  }

  /**
   * Sets the journal directory, returning the builder for method chaining.
   *
   * <p>The journal will write segment files into the provided directory.
   *
   * @param directory The log directory.
   * @return The storage builder.
   * @throws NullPointerException If the {@code directory} is {@code null}
   */
  public SegmentedJournalBuilder withDirectory(final String directory) {
    return withDirectory(Path.of(checkNotNull(directory, "directory cannot be null")));
  }

  /**
   * Sets the journal directory, returning the builder for method chaining.
   *
   * <p>The journal will write segment files into the provided directory.
   *
   * @param directory The journal directory.
   * @return The journal builder.
   * @throws NullPointerException If the {@code directory} is {@code null}
   */
  public SegmentedJournalBuilder withDirectory(final Path directory) {
    this.directory = checkNotNull(directory, "directory cannot be null");
    return this;
  }

  /**
   * Sets the journal directory, returning the builder for method chaining.
   *
   * @param directory The journal directory.
   * @return The journal builder.
   * @deprecated Use {@link #withDirectory(Path)} instead.
   */
  @Deprecated
  public SegmentedJournalBuilder withDirectory(final File directory) {
    return withDirectory(checkNotNull(directory, "directory cannot be null").toPath());
  }

  /**
   * Sets the maximum segment size in bytes, returning the builder for method chaining.
   *
   * <p>The maximum segment size dictates when logs should roll over to new segments. As entries are
   * written to a segment of the log, once the size of the segment surpasses the configured maximum
   * segment size, the log will create a new segment and append new entries to that segment.
   *
   * <p>By default, the maximum segment size is {@code 1024 * 1024 * 32}.
   *
   * @param maxSegmentSize The maximum segment size in bytes.
   * @return The journal builder.
   * @throws IllegalArgumentException If the {@code maxSegmentSize} is not positive
   */
  public SegmentedJournalBuilder withMaxSegmentSize(final int maxSegmentSize) {
    checkArgument(
        maxSegmentSize > SegmentDescriptorSerializer.currentEncodingLength(),
        "maxSegmentSize must be greater than "
            + SegmentDescriptorSerializer.currentEncodingLength());
    this.maxSegmentSize = maxSegmentSize;
    return this;
  }

  /**
   * Sets the minimum free disk space to leave when allocating a new segment
   *
   * @param freeDiskSpace free disk space in bytes
   * @return the storage builder
   * @throws IllegalArgumentException if the {@code freeDiskSpace} is not positive
   */
  public SegmentedJournalBuilder withFreeDiskSpace(final long freeDiskSpace) {
    checkArgument(freeDiskSpace >= 0, "minFreeDiskSpace must be positive");
    this.freeDiskSpace = freeDiskSpace;
    return this;
  }

  public SegmentedJournalBuilder withJournalIndexDensity(final int journalIndexDensity) {
    this.journalIndexDensity = journalIndexDensity;
    return this;
  }

  /**
   * Sets whether segment files are pre-allocated at creation. If true, segment files are
   * pre-allocated to the maximum segment size (see {@link #withMaxSegmentSize(int)}}) at creation
   * before any writes happen.
   *
   * @param segmentAllocator to use to preallocate files
   * @return this builder for chaining
   */
  public SegmentedJournalBuilder withSegmentAllocator(final SegmentAllocator segmentAllocator) {
    this.segmentAllocator = segmentAllocator;
    return this;
  }

  /**
   * Journal flushes taking longer than this threshold are logged as slow.
   *
   * @param slowFlushThreshold the duration above which a flush is logged
   * @return this builder for chaining
   */
  public SegmentedJournalBuilder withSlowFlushThreshold(final Duration slowFlushThreshold) {
    checkNotNull(slowFlushThreshold, "slowFlushThreshold cannot be null");
    checkArgument(slowFlushThreshold.isPositive(), "slowFlushThreshold must be positive");
    this.slowFlushThreshold = slowFlushThreshold;
    return this;
  }

  /**
   * The ID of the partition on which this journal resides. This is used primarily for
   * observability, e.g. in {@link JournalMetrics}.
   *
   * @param partitionId the journal's partition ID
   * @return this builder for chaining
   */
  public SegmentedJournalBuilder withPartitionId(final int partitionId) {
    this.partitionId = partitionId;
    return this;
  }

  /**
   * @param metaStore journal metastore to update lastFlushedIndex
   * @return this builder for chaining
   */
  public SegmentedJournalBuilder withMetaStore(final JournalMetaStore metaStore) {
    journalMetaStore = metaStore;
    return this;
  }

  /**
   * @param flushFailure where the journal records its first failed sync, and checks for one before
   *     every write; shared with the other data of the partition, so that a failed sync of any of
   *     it stops the journal too
   * @return this builder for chaining
   */
  public SegmentedJournalBuilder withFlushFailure(final StickyFlushFailure flushFailure) {
    this.flushFailure = requireNonNull(flushFailure, "must specify a flush failure");
    return this;
  }

  public SegmentedJournal build() {
    final var journalIndex = new SparseJournalIndex(journalIndexDensity);
    final var journalMetrics = new JournalMetrics(meterRegistry, slowFlushThreshold, name);
    final var segmentLoader = new SegmentLoader(freeDiskSpace, journalMetrics, segmentAllocator);
    final var metaStore = requireNonNull(journalMetaStore, "must specify a journal meta store");
    final var journalName = name;
    final var segmentsManager =
        new SegmentsManager(
            journalIndex,
            maxSegmentSize,
            directory,
            name,
            segmentLoader,
            journalMetrics,
            metaStore,
            SEGMENT_DELETION_EXECUTOR,
            () -> SegmentsManager.newBackgroundIoExecutor(journalName),
            flushFailure);

    return new SegmentedJournal(
        journalIndex, segmentsManager, journalMetrics, metaStore, flushFailure);
  }
}
